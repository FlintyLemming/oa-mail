package moe.flinty.oamail.connection

import java.io.IOException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import moe.flinty.oamail.core.IdentityKey
import moe.flinty.oamail.core.SessionStamp

class StaleSessionException : IOException("Session is no longer current")

class SessionRuntime {
    private val mutex = Mutex()
    private val state = MutableStateFlow<SessionStamp?>(null)
    val current: StateFlow<SessionStamp?> = state.asStateFlow()

    suspend fun activate(identity: IdentityKey): SessionStamp = barrier { activateLocked(identity) }

    fun requireCurrent(stamp: SessionStamp) {
        if (state.value != stamp) throw StaleSessionException()
    }

    suspend fun <T> barrier(block: suspend () -> T): T = mutex.withLock { block() }

    suspend fun <T> barrier(stamp: SessionStamp, block: suspend () -> T): T = barrier {
        requireCurrent(stamp)
        block()
    }

    private var epoch = 0L

    internal fun activateLocked(identity: IdentityKey): SessionStamp {
        epoch = Math.incrementExact(epoch)
        return SessionStamp(identity, epoch).also { state.value = it }
    }

    internal fun invalidateLocked() { state.value = null }
}
