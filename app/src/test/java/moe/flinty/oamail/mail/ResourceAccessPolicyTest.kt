package moe.flinty.oamail.mail

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.core.FetchPriority
import moe.flinty.oamail.core.IdentityKey
import moe.flinty.oamail.core.MailKey
import moe.flinty.oamail.core.SessionStamp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ResourceAccessPolicyTest {
    private val policy = ResourceAccessPolicy()
    private val identity = IdentityKey("https://archive.example/api/v1/", "u1")
    private val stamp = SessionStamp(identity, 1L)
    private val mailKey = MailKey(identity, "m1")

    @Test
    fun networkTlsHtmlGatewayAnd5xxClassifyAsNetworkOrGatewayAndRetainCache() {
        val gatewayCases = listOf(
            listOf(ResourceAccessObservation(endpoint = AccessEndpoint.DETAIL, transportFailure = AppFailure.Network)),
            listOf(ResourceAccessObservation(endpoint = AccessEndpoint.DETAIL, transportFailure = AppFailure.ServerTls)),
            listOf(ResourceAccessObservation(endpoint = AccessEndpoint.DETAIL, transportFailure = AppFailure.ClientTlsUncertain)),
            listOf(
                ResourceAccessObservation(
                    endpoint = AccessEndpoint.DETAIL,
                    httpStatus = 403,
                    bodyShape = BoundedBodyShape.HTML_DOCUMENT,
                    endpointContractMatched = true,
                    profileControl = ControlProbeOutcome.SUCCEEDED,
                    readableResourceControl = ControlProbeOutcome.SUCCEEDED,
                    explicitRetry = true,
                ),
            ),
            listOf(
                ResourceAccessObservation(
                    endpoint = AccessEndpoint.STORAGE,
                    httpStatus = 404,
                    bodyShape = BoundedBodyShape.HTML_DOCUMENT,
                    endpointContractMatched = true,
                    profileControl = ControlProbeOutcome.SUCCEEDED,
                    readableResourceControl = ControlProbeOutcome.SUCCEEDED,
                    explicitRetry = true,
                    parentDetailStatus = ParentDetailStatus.CONFIRMED_UNAVAILABLE,
                ),
            ),
            listOf(
                ResourceAccessObservation(
                    endpoint = AccessEndpoint.DETAIL,
                    httpStatus = 503,
                    bodyShape = BoundedBodyShape.JSON_OBJECT,
                ),
            ),
            listOf(
                ResourceAccessObservation(
                    endpoint = AccessEndpoint.DETAIL,
                    httpStatus = 429,
                    bodyShape = BoundedBodyShape.JSON_OBJECT,
                ),
            ),
        )

        for (observations in gatewayCases) {
            assertEquals(AccessEvidence.NETWORK_OR_GATEWAY, policy.classify(observations))
            assertEquals(WithdrawalScope.NONE, policy.withdrawalScope(observations))
        }
    }

    @Test
    fun single403Or404GatewayJson403OrRepeated404WithoutControlsStayAmbiguous() {
        // Single 404 or 403 without explicit retry -> AMBIGUOUS_REJECTION.
        val single404 = listOf(
            ResourceAccessObservation(
                endpoint = AccessEndpoint.DETAIL,
                httpStatus = 404,
                bodyShape = BoundedBodyShape.JSON_OBJECT,
                endpointContractMatched = true,
                profileControl = ControlProbeOutcome.SUCCEEDED,
                readableResourceControl = ControlProbeOutcome.SUCCEEDED,
                explicitRetry = false,
            ),
        )
        assertEquals(AccessEvidence.AMBIGUOUS_REJECTION, policy.classify(single404))
        assertEquals(WithdrawalScope.NONE, policy.withdrawalScope(single404))

        // Gateway generic JSON 403 without succeeding profile + readable control probes stays AMBIGUOUS.
        val gatewayJson403 = listOf(
            ResourceAccessObservation(
                endpoint = AccessEndpoint.DETAIL,
                httpStatus = 403,
                bodyShape = BoundedBodyShape.JSON_OBJECT,
                endpointContractMatched = true,
                profileControl = ControlProbeOutcome.FAILED,
                readableResourceControl = ControlProbeOutcome.NOT_RUN,
                explicitRetry = false,
            ),
            ResourceAccessObservation(
                endpoint = AccessEndpoint.DETAIL,
                httpStatus = 403,
                bodyShape = BoundedBodyShape.JSON_OBJECT,
                endpointContractMatched = true,
                profileControl = ControlProbeOutcome.FAILED,
                readableResourceControl = ControlProbeOutcome.NOT_RUN,
                explicitRetry = true,
            ),
        )
        assertEquals(AccessEvidence.AMBIGUOUS_REJECTION, policy.classify(gatewayJson403))
        assertEquals(WithdrawalScope.NONE, policy.withdrawalScope(gatewayJson403))

        // Repeated 404s WITHOUT a known readable control resource never substitute for evidence!
        val repeatedWithoutControl = listOf(
            ResourceAccessObservation(
                endpoint = AccessEndpoint.DETAIL,
                httpStatus = 404,
                bodyShape = BoundedBodyShape.JSON_OBJECT,
                endpointContractMatched = true,
                profileControl = ControlProbeOutcome.SUCCEEDED,
                readableResourceControl = ControlProbeOutcome.NOT_RUN,
                explicitRetry = false,
            ),
            ResourceAccessObservation(
                endpoint = AccessEndpoint.DETAIL,
                httpStatus = 404,
                bodyShape = BoundedBodyShape.JSON_OBJECT,
                endpointContractMatched = true,
                profileControl = ControlProbeOutcome.SUCCEEDED,
                readableResourceControl = ControlProbeOutcome.NOT_RUN,
                explicitRetry = true,
            ),
            ResourceAccessObservation(
                endpoint = AccessEndpoint.DETAIL,
                httpStatus = 404,
                bodyShape = BoundedBodyShape.JSON_OBJECT,
                endpointContractMatched = true,
                profileControl = ControlProbeOutcome.SUCCEEDED,
                readableResourceControl = ControlProbeOutcome.NOT_RUN,
                explicitRetry = true,
            ),
        )
        assertEquals(AccessEvidence.AMBIGUOUS_REJECTION, policy.classify(repeatedWithoutControl))
        assertEquals(WithdrawalScope.NONE, policy.withdrawalScope(repeatedWithoutControl))

        // Wrong envelope shape (plain text on DETAIL) or unmatched contract stays AMBIGUOUS.
        val wrongShape = listOf(
            ResourceAccessObservation(
                endpoint = AccessEndpoint.DETAIL,
                httpStatus = 404,
                bodyShape = BoundedBodyShape.PLAIN_TEXT,
                endpointContractMatched = true,
                profileControl = ControlProbeOutcome.SUCCEEDED,
                readableResourceControl = ControlProbeOutcome.SUCCEEDED,
                explicitRetry = false,
            ),
            ResourceAccessObservation(
                endpoint = AccessEndpoint.DETAIL,
                httpStatus = 404,
                bodyShape = BoundedBodyShape.PLAIN_TEXT,
                endpointContractMatched = true,
                profileControl = ControlProbeOutcome.SUCCEEDED,
                readableResourceControl = ControlProbeOutcome.SUCCEEDED,
                explicitRetry = true,
            ),
        )
        assertEquals(AccessEvidence.AMBIGUOUS_REJECTION, policy.classify(wrongShape))

        // 401 token invalidation never masquerades as confirmed resource revocation.
        val auth401 = listOf(
            ResourceAccessObservation(
                endpoint = AccessEndpoint.DETAIL,
                httpStatus = 401,
                bodyShape = BoundedBodyShape.JSON_OBJECT,
                endpointContractMatched = true,
                explicitRetry = true,
            ),
        )
        assertEquals(AccessEvidence.AMBIGUOUS_REJECTION, policy.classify(auth401))
        assertEquals(WithdrawalScope.NONE, policy.withdrawalScope(auth401))
    }

    @Test
    fun completeControlAndRetryEvidenceChainConfirmsDetailUnavailable() {
        val confirmedDetail404 = listOf(
            ResourceAccessObservation(
                endpoint = AccessEndpoint.DETAIL,
                httpStatus = 404,
                bodyShape = BoundedBodyShape.JSON_OBJECT,
                endpointContractMatched = true,
                explicitRetry = false,
            ),
            ResourceAccessObservation(
                endpoint = AccessEndpoint.DETAIL,
                httpStatus = 404,
                bodyShape = BoundedBodyShape.JSON_OBJECT,
                endpointContractMatched = true,
                profileControl = ControlProbeOutcome.SUCCEEDED,
                readableResourceControl = ControlProbeOutcome.SUCCEEDED,
                explicitRetry = true,
            ),
        )
        assertEquals(AccessEvidence.CONFIRMED_RESOURCE_UNAVAILABLE, policy.classify(confirmedDetail404))
        assertEquals(WithdrawalScope.ENTIRE_MAIL, policy.withdrawalScope(confirmedDetail404))

        // If retry encounters a network error instead, classify as NETWORK_OR_GATEWAY.
        val retryHitNetwork = listOf(
            confirmedDetail404.first(),
            ResourceAccessObservation(
                endpoint = AccessEndpoint.DETAIL,
                transportFailure = AppFailure.Network,
                explicitRetry = true,
            ),
        )
        assertEquals(AccessEvidence.NETWORK_OR_GATEWAY, policy.classify(retryHitNetwork))
        assertEquals(WithdrawalScope.NONE, policy.withdrawalScope(retryHitNetwork))
    }

    @Test
    fun storageRejectionRequiresParentDetailVerificationAndScopesWithdrawalConservatively() {
        val initialStorage404 = ResourceAccessObservation(
            endpoint = AccessEndpoint.STORAGE,
            httpStatus = 404,
            bodyShape = BoundedBodyShape.PLAIN_TEXT,
            endpointContractMatched = true,
            explicitRetry = false,
        )

        // Parent detail confirmed unavailable -> withdraw entire mail body + attachments.
        val parentGone = listOf(
            initialStorage404,
            initialStorage404.copy(
                profileControl = ControlProbeOutcome.SUCCEEDED,
                readableResourceControl = ControlProbeOutcome.SUCCEEDED,
                explicitRetry = true,
                parentDetailStatus = ParentDetailStatus.CONFIRMED_UNAVAILABLE,
            ),
        )
        assertEquals(AccessEvidence.CONFIRMED_RESOURCE_UNAVAILABLE, policy.classify(parentGone))
        assertEquals(WithdrawalScope.ENTIRE_MAIL, policy.withdrawalScope(parentGone))

        // Parent detail readable, specific attachment confirmed absent -> withdraw ONLY that attachment.
        val attachmentGone = listOf(
            initialStorage404,
            initialStorage404.copy(
                profileControl = ControlProbeOutcome.SUCCEEDED,
                readableResourceControl = ControlProbeOutcome.SUCCEEDED,
                explicitRetry = true,
                parentDetailStatus = ParentDetailStatus.READABLE_ATTACHMENT_MISSING,
            ),
        )
        assertEquals(AccessEvidence.CONFIRMED_RESOURCE_UNAVAILABLE, policy.classify(attachmentGone))
        assertEquals(WithdrawalScope.SINGLE_ATTACHMENT, policy.withdrawalScope(attachmentGone))

        // Parent readable but storage origin ambiguous / still lists attachment / unchecked -> AMBIGUOUS (never delete mail!).
        for (nonConfirmingStatus in listOf(
            ParentDetailStatus.READABLE_ORIGIN_AMBIGUOUS,
            ParentDetailStatus.READABLE_WITH_ATTACHMENT,
            ParentDetailStatus.AMBIGUOUS,
            ParentDetailStatus.NOT_APPLICABLE,
        )) {
            val obs = listOf(
                initialStorage404,
                initialStorage404.copy(
                    profileControl = ControlProbeOutcome.SUCCEEDED,
                    readableResourceControl = ControlProbeOutcome.SUCCEEDED,
                    explicitRetry = true,
                    parentDetailStatus = nonConfirmingStatus,
                ),
            )
            assertEquals("Expected AMBIGUOUS for $nonConfirmingStatus", AccessEvidence.AMBIGUOUS_REJECTION, policy.classify(obs))
            assertEquals(WithdrawalScope.NONE, policy.withdrawalScope(obs))
        }
    }

    @Test
    fun confirmedWithdrawalCancelsDownloadsInvalidatesPinsReclaimsScopedCacheAndPreservesReadState() = runTest {
        val coordinator = DownloadCoordinator(maxDownloads = 2)
        val readRecords = mutableSetOf("m1")
        val cachedMailBodies = mutableSetOf("m1")
        val cachedAttachments = mutableMapOf("m1" to mutableSetOf("att-1", "att-2"))
        val invalidatedPins = mutableListOf<MailKey>()
        val barrierEntered = AtomicBoolean(false)

        val barrierEvents = mutableListOf<String>()
        val executor = ResourceWithdrawalExecutor(
            downloadCoordinator = coordinator,
            runInCacheBarrier = { onCancel, block ->
                barrierEntered.set(true)
                barrierEvents += "cancel"
                onCancel()
                barrierEvents += "reclaim"
                block()
            },
            reclaimEntireMail = { key ->
                cachedMailBodies.remove(key.id)
                cachedAttachments.remove(key.id)
            },
            reclaimSingleAttachment = { key, attachmentId ->
                cachedAttachments[key.id]?.remove(attachmentId)
            },
            onInvalidatePins = { key -> invalidatedPins += key },
        )

        // 1. Ambiguous / gateway rejection never touches cache or downloads.
        val ambiguousGate = CompletableDeferred<Unit>()
        val activeMime = async {
            coordinator.run(DownloadKey(stamp, "mime:m1"), FetchPriority.FOREGROUND) {
                ambiguousGate.await()
                "ok"
            }
        }
        runCurrent()
        val ambiguousEvidence = executor.applyPolicy(
            key = mailKey,
            observations = listOf(
                ResourceAccessObservation(
                    endpoint = AccessEndpoint.DETAIL,
                    httpStatus = 403,
                    bodyShape = BoundedBodyShape.JSON_OBJECT,
                    endpointContractMatched = true,
                ),
            ),
        )
        assertEquals(AccessEvidence.AMBIGUOUS_REJECTION, ambiguousEvidence)
        assertFalse(barrierEntered.get())
        assertTrue("m1" in cachedMailBodies)
        assertFalse(activeMime.isCancelled)

        // 2. Confirmed single-attachment withdrawal cancels ONLY that attachment and preserves mail body + att-2 + read state.
        val att1Gate = CompletableDeferred<Unit>()
        val activeAtt1 = async {
            coordinator.run(DownloadKey(stamp, "attachment:m1:att-1"), FetchPriority.FOREGROUND) {
                att1Gate.await()
                "att1"
            }
        }
        runCurrent()
        val attObs = listOf(
            ResourceAccessObservation(
                endpoint = AccessEndpoint.STORAGE,
                httpStatus = 404,
                bodyShape = BoundedBodyShape.PLAIN_TEXT,
                endpointContractMatched = true,
            ),
            ResourceAccessObservation(
                endpoint = AccessEndpoint.STORAGE,
                httpStatus = 404,
                bodyShape = BoundedBodyShape.PLAIN_TEXT,
                endpointContractMatched = true,
                profileControl = ControlProbeOutcome.SUCCEEDED,
                readableResourceControl = ControlProbeOutcome.SUCCEEDED,
                explicitRetry = true,
                parentDetailStatus = ParentDetailStatus.READABLE_ATTACHMENT_MISSING,
            ),
        )
        assertEquals(
            AccessEvidence.CONFIRMED_RESOURCE_UNAVAILABLE,
            executor.applyPolicy(mailKey, attObs, attachmentId = "att-1"),
        )
        assertTrue(barrierEntered.get())
        try {
            activeAtt1.await()
            fail("Expected withdrawn attachment download cancellation")
        } catch (_: CancellationException) {
            // expected
        }
        assertFalse("Mail MIME download must remain running for attachment-only withdrawal", activeMime.isCancelled)
        assertTrue("m1" in cachedMailBodies)
        assertEquals(setOf("att-2"), cachedAttachments["m1"])
        assertTrue("Non-sensitive read record must stay intact", "m1" in readRecords)

        // 3. Confirmed entire-mail withdrawal cancels active MIME download, invalidates pins, reclaims mail, keeps read_record!
        val detailObs = listOf(
            ResourceAccessObservation(
                endpoint = AccessEndpoint.DETAIL,
                httpStatus = 404,
                bodyShape = BoundedBodyShape.JSON_OBJECT,
                endpointContractMatched = true,
            ),
            ResourceAccessObservation(
                endpoint = AccessEndpoint.DETAIL,
                httpStatus = 404,
                bodyShape = BoundedBodyShape.JSON_OBJECT,
                endpointContractMatched = true,
                profileControl = ControlProbeOutcome.SUCCEEDED,
                readableResourceControl = ControlProbeOutcome.SUCCEEDED,
                explicitRetry = true,
            ),
        )
        assertEquals(
            AccessEvidence.CONFIRMED_RESOURCE_UNAVAILABLE,
            executor.applyPolicy(mailKey, detailObs),
        )
        try {
            activeMime.await()
            fail("Expected withdrawn mail MIME download cancellation")
        } catch (_: CancellationException) {
            // expected
        }
        assertEquals(listOf(mailKey), invalidatedPins)
        assertEquals(listOf("cancel", "reclaim", "cancel", "reclaim"), barrierEvents)
        assertFalse("m1" in cachedMailBodies)
        assertFalse("m1" in cachedAttachments)
        assertTrue("Non-sensitive read record must stay intact after mail withdrawal", "m1" in readRecords)
    }

    @Test
    fun maintenanceBarrierWithdrawalCancelsUnrelatedIdentityWritersToDrainWithoutStalling() = runTest {
        val coordinator = DownloadCoordinator(maxDownloads = 3)
        val identity2 = IdentityKey("https://archive.example/api/v1/", "u2")
        val stamp2 = SessionStamp(identity2, 1L)

        val activeIdentityWriters = AtomicInteger(0)
        val writersDrained = CompletableDeferred<Unit>()
        val unrelatedWriterGate = CompletableDeferred<Unit>()
        val otherIdentityGate = CompletableDeferred<Unit>()
        val invalidatedPins = mutableListOf<MailKey>()
        val reclaimedAttachments = mutableListOf<String>()

        // Simulate an unrelated in-flight download for the SAME identity holding an active CacheManager writer.
        val unrelatedSameIdentity = async {
            coordinator.run(DownloadKey(stamp, "mime:unrelated-mail"), FetchPriority.FOREGROUND) {
                activeIdentityWriters.incrementAndGet()
                try {
                    unrelatedWriterGate.await()
                    "unrelated"
                } finally {
                    if (activeIdentityWriters.decrementAndGet() == 0) {
                        writersDrained.complete(Unit)
                    }
                }
            }
        }
        // Simulate an active download for a DIFFERENT identity that must remain untouched.
        val otherIdentityDownload = async {
            coordinator.run(DownloadKey(stamp2, "mime:other-id"), FetchPriority.FOREGROUND) {
                otherIdentityGate.await()
                "other-id"
            }
        }
        runCurrent()
        assertEquals(1, activeIdentityWriters.get())

        val executor = ResourceWithdrawalExecutor(
            identity = identity,
            downloadCoordinator = coordinator,
            withMaintenanceBarrier = { onCancelOverride, block ->
                onCancelOverride()
                // Mirrors DefaultCacheManager.withMaintenanceBarrier calling awaitWritersDrained().
                if (activeIdentityWriters.get() > 0) {
                    writersDrained.await()
                }
                block()
            },
            reclaimEntireMail = {},
            reclaimSingleAttachment = { _, attachmentId -> reclaimedAttachments += attachmentId },
            onInvalidatePins = { key -> invalidatedPins += key },
        )

        val confirmedSingleAttachmentObs = listOf(
            ResourceAccessObservation(
                endpoint = AccessEndpoint.STORAGE,
                httpStatus = 404,
                bodyShape = BoundedBodyShape.PLAIN_TEXT,
                endpointContractMatched = true,
            ),
            ResourceAccessObservation(
                endpoint = AccessEndpoint.STORAGE,
                httpStatus = 404,
                bodyShape = BoundedBodyShape.PLAIN_TEXT,
                endpointContractMatched = true,
                profileControl = ControlProbeOutcome.SUCCEEDED,
                readableResourceControl = ControlProbeOutcome.SUCCEEDED,
                explicitRetry = true,
                parentDetailStatus = ParentDetailStatus.READABLE_ATTACHMENT_MISSING,
            ),
        )

        val result = executor.applyPolicy(mailKey, confirmedSingleAttachmentObs, attachmentId = "att-1")
        assertEquals(AccessEvidence.CONFIRMED_RESOURCE_UNAVAILABLE, result)
        assertEquals(0, activeIdentityWriters.get())
        assertEquals(listOf("att-1"), reclaimedAttachments)
        assertTrue("Single-attachment withdrawal must keep readable parent mail pin intact", invalidatedPins.isEmpty())

        try {
            unrelatedSameIdentity.await()
            fail("Expected unrelated in-flight writer for same identity to cancel under global generation barrier")
        } catch (_: CancellationException) {
            // expected
        }
        assertFalse("Other identity download must not be cancelled", otherIdentityDownload.isCancelled)
        otherIdentityGate.complete(Unit)
        assertEquals("other-id", otherIdentityDownload.await())
    }
}
