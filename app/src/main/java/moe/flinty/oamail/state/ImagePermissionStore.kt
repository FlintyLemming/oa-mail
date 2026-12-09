package moe.flinty.oamail.state

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import moe.flinty.oamail.core.IdentityKey

interface ImagePermissionStore {
    suspend fun allow(sender: String)
    suspend fun revoke(sender: String)
    val allowed: Flow<Set<String>>
}

class DefaultImagePermissionStore(
    private val identity: IdentityKey,
    database: UserStateDatabase,
) : ImagePermissionStore {
    private val dao = database.imagePermissionDao()

    override val allowed: Flow<Set<String>> = dao.observeAll()
        .map { senders -> senders.toSet() }
        .distinctUntilChanged()

    override suspend fun allow(sender: String) {
        val normalized = normalizeSenderAddress(sender)
        dao.insert(ImagePermissionEntity(sender = normalized))
    }

    override suspend fun revoke(sender: String) {
        val normalized = normalizeSenderAddress(sender)
        dao.delete(normalized)
    }

    fun isScopedTo(candidate: IdentityKey): Boolean = candidate == identity

    override fun toString(): String = "DefaultImagePermissionStore(redacted)"
}
