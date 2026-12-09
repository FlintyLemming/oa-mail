package moe.flinty.oamail.mail

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.flinty.oamail.cache.CacheObjectKind
import moe.flinty.oamail.cache.DefaultCacheManager
import moe.flinty.oamail.cache.EncryptedObjectStore
import moe.flinty.oamail.cache.ObjectId
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.core.IdentityKey
import moe.flinty.oamail.core.MailKey

enum class AccessEvidence {
    NETWORK_OR_GATEWAY,
    AMBIGUOUS_REJECTION,
    CONFIRMED_RESOURCE_UNAVAILABLE,
}

enum class WithdrawalScope {
    NONE,
    ENTIRE_MAIL,
    SINGLE_ATTACHMENT,
}

enum class AccessEndpoint {
    DETAIL,
    STORAGE,
}

enum class BoundedBodyShape {
    EMPTY,
    JSON_OBJECT,
    JSON_ARRAY,
    PLAIN_TEXT,
    HTML_DOCUMENT,
    BINARY_OR_OTHER,
}

enum class ControlProbeOutcome {
    NOT_RUN,
    SUCCEEDED,
    FAILED,
}

enum class ParentDetailStatus {
    NOT_APPLICABLE,
    READABLE_WITH_ATTACHMENT,
    READABLE_ATTACHMENT_MISSING,
    READABLE_ORIGIN_AMBIGUOUS,
    CONFIRMED_UNAVAILABLE,
    AMBIGUOUS,
}

/**
 * Sanitized evidence record for resource access failures.
 * Never retains raw response bodies or localized error message substrings.
 */
data class ResourceAccessObservation(
    val endpoint: AccessEndpoint,
    val transportFailure: AppFailure? = null,
    val httpStatus: Int? = null,
    val bodyShape: BoundedBodyShape = BoundedBodyShape.EMPTY,
    val endpointContractMatched: Boolean = false,
    val profileControl: ControlProbeOutcome = ControlProbeOutcome.NOT_RUN,
    val readableResourceControl: ControlProbeOutcome = ControlProbeOutcome.NOT_RUN,
    val explicitRetry: Boolean = false,
    val parentDetailStatus: ParentDetailStatus = ParentDetailStatus.NOT_APPLICABLE,
)

/**
 * Conservative classifier for OpenArchiver resource rejections.
 *
 * OpenArchiver currently returns JSON 404 for missing/unauthorized detail records, plain-text 404
 * for missing/unauthorized storage paths, and localized `{message}` 403 for capability denials
 * without stable business error codes. Therefore we never match localized error text and never
 * withdraw cache on a single 403/404, gateway response, or repeated errors lacking control probes.
 */
class ResourceAccessPolicy {
    fun classify(observations: List<ResourceAccessObservation>): AccessEvidence {
        if (observations.isEmpty()) return AccessEvidence.AMBIGUOUS_REJECTION
        val latest = observations.last()
        if (isNetworkOrGateway(latest)) {
            return AccessEvidence.NETWORK_OR_GATEWAY
        }
        if (observations.all(::isNetworkOrGateway)) {
            return AccessEvidence.NETWORK_OR_GATEWAY
        }
        return if (withdrawalScopeFor(observations) != WithdrawalScope.NONE) {
            AccessEvidence.CONFIRMED_RESOURCE_UNAVAILABLE
        } else {
            AccessEvidence.AMBIGUOUS_REJECTION
        }
    }

    fun withdrawalScope(observations: List<ResourceAccessObservation>): WithdrawalScope {
        if (observations.isEmpty()) return WithdrawalScope.NONE
        val latest = observations.last()
        if (isNetworkOrGateway(latest)) return WithdrawalScope.NONE
        return withdrawalScopeFor(observations)
    }

    private fun withdrawalScopeFor(observations: List<ResourceAccessObservation>): WithdrawalScope {
        val latest = observations.last()
        if (!latest.explicitRetry) return WithdrawalScope.NONE
        if (!latest.endpointContractMatched) return WithdrawalScope.NONE
        if (latest.profileControl != ControlProbeOutcome.SUCCEEDED) return WithdrawalScope.NONE
        if (latest.readableResourceControl != ControlProbeOutcome.SUCCEEDED) return WithdrawalScope.NONE

        // Must have an initial matching-endpoint contract rejection BEFORE the confirming explicit retry.
        val hasInitialRejection = observations.dropLast(1).any { obs ->
            obs.endpoint == latest.endpoint &&
                obs.endpointContractMatched &&
                !isNetworkOrGateway(obs) &&
                isContractRejection(obs)
        }
        if (!hasInitialRejection || !isContractRejection(latest)) {
            return WithdrawalScope.NONE
        }

        return when (latest.endpoint) {
            AccessEndpoint.DETAIL -> WithdrawalScope.ENTIRE_MAIL
            AccessEndpoint.STORAGE -> when (latest.parentDetailStatus) {
                ParentDetailStatus.CONFIRMED_UNAVAILABLE -> WithdrawalScope.ENTIRE_MAIL
                ParentDetailStatus.READABLE_ATTACHMENT_MISSING -> WithdrawalScope.SINGLE_ATTACHMENT
                ParentDetailStatus.READABLE_WITH_ATTACHMENT,
                ParentDetailStatus.READABLE_ORIGIN_AMBIGUOUS,
                ParentDetailStatus.AMBIGUOUS,
                ParentDetailStatus.NOT_APPLICABLE,
                -> WithdrawalScope.NONE
            }
        }
    }

    private fun isNetworkOrGateway(obs: ResourceAccessObservation): Boolean {
        when (obs.transportFailure) {
            AppFailure.Network,
            AppFailure.ServerTls,
            AppFailure.ClientTlsUncertain,
            AppFailure.Gateway,
            AppFailure.Redirect,
            AppFailure.Server,
            is AppFailure.RateLimited,
            -> return true
            else -> Unit
        }
        if (obs.bodyShape == BoundedBodyShape.HTML_DOCUMENT) return true
        val status = obs.httpStatus ?: return false
        return status in 300..399 || status == 408 || status == 429 || status in 500..599
    }

    private fun isContractRejection(obs: ResourceAccessObservation): Boolean {
        val status = obs.httpStatus ?: return false
        return when (obs.endpoint) {
            AccessEndpoint.DETAIL ->
                (status == 403 || status == 404 || status == 410) &&
                    obs.bodyShape == BoundedBodyShape.JSON_OBJECT
            AccessEndpoint.STORAGE -> when (status) {
                403 -> obs.bodyShape == BoundedBodyShape.JSON_OBJECT
                404, 410 -> obs.bodyShape == BoundedBodyShape.PLAIN_TEXT ||
                    obs.bodyShape == BoundedBodyShape.JSON_OBJECT
                else -> false
            }
        }
    }
}

/**
 * Executes confirmed resource cache withdrawal under [DefaultCacheManager]'s maintenance barrier,
 * canceling active downloads and invalidating active reader pins while preserving non-sensitive
 * local read state (`UserStateDatabase.read_record`).
 */
class ResourceWithdrawalExecutor(
    private val policy: ResourceAccessPolicy = ResourceAccessPolicy(),
    private val downloadCoordinator: DownloadCoordinator,
    private val runInCacheBarrier: suspend (onCancel: suspend () -> Unit, block: suspend () -> Unit) -> Unit,
    private val reclaimEntireMail: suspend (MailKey) -> Unit,
    private val reclaimSingleAttachment: suspend (MailKey, String) -> Unit,
    private val onInvalidatePins: suspend (MailKey) -> Unit = {},
    private val onInvalidateAttachment: suspend (MailKey, String) -> Unit = { _, _ -> },
) {
    internal constructor(
        identity: IdentityKey,
        downloadCoordinator: DownloadCoordinator,
        withMaintenanceBarrier: suspend (onCancelOverride: suspend () -> Unit, block: suspend () -> Unit) -> Unit,
        reclaimEntireMail: suspend (MailKey) -> Unit,
        reclaimSingleAttachment: suspend (MailKey, String) -> Unit,
        policy: ResourceAccessPolicy = ResourceAccessPolicy(),
        onInvalidatePins: suspend (MailKey) -> Unit = {},
        onInvalidateAttachment: suspend (MailKey, String) -> Unit = { _, _ -> },
    ) : this(
        policy = policy,
        downloadCoordinator = downloadCoordinator,
        runInCacheBarrier = { onCancel, block ->
            withMaintenanceBarrier(
                {
                    onCancel()
                    // Global bumpGeneration=true invalidates every active ticket for this identity,
                    // so cancel all in-flight identity downloads to let awaitWritersDrained() complete immediately.
                    downloadCoordinator.cancelIdentity(identity)
                },
                block,
            )
        },
        reclaimEntireMail = reclaimEntireMail,
        reclaimSingleAttachment = reclaimSingleAttachment,
        onInvalidatePins = onInvalidatePins,
        onInvalidateAttachment = onInvalidateAttachment,
    )

    constructor(
        cacheManager: DefaultCacheManager,
        objectStore: EncryptedObjectStore,
        downloadCoordinator: DownloadCoordinator,
        policy: ResourceAccessPolicy = ResourceAccessPolicy(),
        onInvalidatePins: suspend (MailKey) -> Unit = {},
        onInvalidateAttachment: suspend (MailKey, String) -> Unit = { _, _ -> },
    ) : this(
        identity = cacheManager.identity,
        downloadCoordinator = downloadCoordinator,
        withMaintenanceBarrier = { onCancelOverride, block ->
            cacheManager.withMaintenanceBarrier(
                bumpGeneration = true,
                onCancelOverride = onCancelOverride,
            ) {
                block()
            }
        },
        reclaimEntireMail = { key ->
            reclaimMailCacheRowsAndObjects(cacheManager, objectStore, key)
        },
        reclaimSingleAttachment = { key, attachmentId ->
            reclaimAttachmentCacheRowsAndObjects(cacheManager, objectStore, key, attachmentId)
        },
        policy = policy,
        onInvalidatePins = onInvalidatePins,
        onInvalidateAttachment = onInvalidateAttachment,
    )

    suspend fun applyPolicy(
        key: MailKey,
        observations: List<ResourceAccessObservation>,
        attachmentId: String? = null,
    ): AccessEvidence {
        val evidence = policy.classify(observations)
        val scope = policy.withdrawalScope(observations)
        if (evidence != AccessEvidence.CONFIRMED_RESOURCE_UNAVAILABLE || scope == WithdrawalScope.NONE) {
            return evidence
        }
        when (scope) {
            WithdrawalScope.ENTIRE_MAIL -> {
                runInCacheBarrier(
                    {
                        downloadCoordinator.cancelMailResources(key)
                        onInvalidatePins(key)
                    },
                ) {
                    reclaimEntireMail(key)
                }
            }
            WithdrawalScope.SINGLE_ATTACHMENT -> {
                val targetAttachmentId = attachmentId?.takeIf { it.isNotBlank() }
                    ?: return AccessEvidence.AMBIGUOUS_REJECTION
                runInCacheBarrier(
                    {
                        downloadCoordinator.cancelResource(
                            key.identity,
                            DownloadCoordinator.attachmentResourceKey(key.id, targetAttachmentId),
                        )
                        onInvalidateAttachment(key, targetAttachmentId)
                    },
                ) {
                    reclaimSingleAttachment(key, targetAttachmentId)
                }
            }
            WithdrawalScope.NONE -> Unit
        }
        return evidence
    }
}

private suspend fun reclaimMailCacheRowsAndObjects(
    cacheManager: DefaultCacheManager,
    objectStore: EncryptedObjectStore,
    key: MailKey,
) {
    val db = cacheManager.openExistingDatabaseForRecovery()
    if (db == null) {
        cacheManager.reconcile()
        return
    }
    val objectIds = withContext(Dispatchers.IO) {
        val ids = LinkedHashSet<String>()
        db.cacheObjectDao().findByMailId(key.id).forEach { ids += it.objectId }
        db.bodyManifestDao().findByMailId(key.id)?.let { manifest ->
            ids += manifest.mimeObjectId
            manifest.htmlObjectId?.let(ids::add)
            manifest.textObjectId?.let(ids::add)
        }
        db.attachmentDao().findByMailId(key.id).mapNotNull { it.objectId }.forEach(ids::add)
        ids.toList()
    }
    cacheManager.writeRecoveryMetadata(growthPages = 0) { txDb ->
        txDb.cacheObjectDao().deleteByMailId(key.id)
        txDb.bodyManifestDao().deleteByMailId(key.id)
        txDb.attachmentDao().deleteByMailId(key.id)
        txDb.mailSourceDao().deleteForMail(key.id)
        txDb.mailDao().deleteById(key.id)
    }
    withContext(Dispatchers.IO) {
        objectIds.forEach { objectId ->
            runCatching { objectStore.deleteIfExists(ObjectId(objectId)) }
        }
    }
    cacheManager.reconcile()
}

private suspend fun reclaimAttachmentCacheRowsAndObjects(
    cacheManager: DefaultCacheManager,
    objectStore: EncryptedObjectStore,
    key: MailKey,
    attachmentId: String,
) {
    val db = cacheManager.openExistingDatabaseForRecovery()
    if (db == null) {
        cacheManager.reconcile()
        return
    }
    val (attachments, allMailObjects) = withContext(Dispatchers.IO) {
        db.attachmentDao().findByMailId(key.id) to db.cacheObjectDao().findByMailId(key.id)
    }
    val matching = attachments.filter { it.id == attachmentId || it.remoteAttachmentId == attachmentId }
    if (matching.isEmpty()) {
        cacheManager.reconcile()
        return
    }
    val nonAttachmentObjectIds = allMailObjects
        .asSequence()
        .filter { it.kind != CacheObjectKind.ATTACHMENT }
        .map { it.objectId }
        .toSet()
    val matchingIds = matching.map { it.id }.toSet()
    val stillReferencedByOtherAttachments = attachments
        .asSequence()
        .filter { it.id !in matchingIds }
        .mapNotNull { it.objectId }
        .toSet()
    val objectsToDelete = matching
        .asSequence()
        .filter { !it.embedded }
        .mapNotNull { it.objectId }
        .filter { it !in nonAttachmentObjectIds && it !in stillReferencedByOtherAttachments }
        .distinct()
        .toList()

    cacheManager.writeRecoveryMetadata(growthPages = 0) { txDb ->
        matching.forEach { att ->
            txDb.attachmentDao().deleteById(att.id)
        }
        objectsToDelete.forEach { objId ->
            txDb.cacheObjectDao().deleteById(objId)
        }
    }
    withContext(Dispatchers.IO) {
        objectsToDelete.forEach { objId ->
            runCatching { objectStore.deleteIfExists(ObjectId(objId)) }
        }
    }
    cacheManager.reconcile()
}
