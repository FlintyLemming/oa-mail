package moe.flinty.oamail.cache

import moe.flinty.oamail.core.FetchPriority

const val KIB: Long = 1_024L
const val MIB: Long = 1_048_576L
const val STREAM_RESERVATION_STEP_BYTES: Long = 64L * KIB

fun prefetchCeiling(limitBytes: Long): Long {
    require(limitBytes >= 0L) { "Cache limit must be non-negative" }
    val quotientPart = Math.multiplyExact(limitBytes / 5L, 4L)
    val remainderPart = (limitBytes % 5L) * 4L / 5L
    return Math.addExact(quotientPart, remainderPart)
}

fun mibToBytes(mib: Long): Long {
    require(mib >= 0L) { "Cache size in MiB must be non-negative" }
    return Math.multiplyExact(mib, MIB)
}

fun roundUpToBlock(bytes: Long, blockSize: Long): Long {
    require(bytes >= 0L) { "Byte count must be non-negative" }
    require(blockSize > 0L) { "Block size must be positive" }
    if (bytes == 0L) return 0L
    val remainder = bytes % blockSize
    if (remainder == 0L) return bytes
    return Math.addExact(bytes, blockSize - remainder)
}

/**
 * In-memory accounting ledger for actual on-disk bytes and active unconsumed reservations.
 * Callers must guard all access under a single manager synchronization lock.
 */
class CacheBudget(
    initialLimitBytes: Long,
    initialActualBytes: Long = 0L,
) {
    init {
        require(initialLimitBytes >= 0L) { "Cache limit must be non-negative" }
        require(initialActualBytes >= 0L) { "Initial actual bytes must be non-negative" }
    }

    var limitBytes: Long = initialLimitBytes
        private set

    var actualBytes: Long = initialActualBytes
        private set

    var reservedBytes: Long = 0L
        private set

    val totalCommittedBytes: Long
        get() = Math.addExact(actualBytes, reservedBytes)

    fun ceilingFor(priority: FetchPriority): Long = when (priority) {
        FetchPriority.FOREGROUND -> limitBytes
        FetchPriority.PREFETCH -> prefetchCeiling(limitBytes)
    }

    fun availableFor(priority: FetchPriority): Long {
        val ceiling = ceilingFor(priority)
        val committed = totalCommittedBytes
        return if (committed >= ceiling) 0L else ceiling - committed
    }

    fun tryReserve(bytes: Long, priority: FetchPriority): Boolean {
        require(bytes >= 0L) { "Reservation bytes must be non-negative" }
        val ceiling = ceilingFor(priority)
        val projected = try {
            Math.addExact(totalCommittedBytes, bytes)
        } catch (_: ArithmeticException) {
            return false
        }
        if (projected > ceiling) return false
        reservedBytes = Math.addExact(reservedBytes, bytes)
        return true
    }

    fun release(bytes: Long) {
        require(bytes >= 0L) { "Release bytes must be non-negative" }
        require(bytes <= reservedBytes) {
            "Cannot release more bytes than currently reserved"
        }
        reservedBytes -= bytes
    }

    /**
     * Converts [reservedConsumed] bytes from active unconsumed reservations into flushed on-disk
     * [actualGrowth] bytes without double-counting already-flushed data.
     */
    fun consume(reservedConsumed: Long, actualGrowth: Long = reservedConsumed) {
        require(reservedConsumed >= 0L) { "Consumed bytes must be non-negative" }
        require(actualGrowth >= 0L) { "Actual growth bytes must be non-negative" }
        require(reservedConsumed <= reservedBytes) {
            "Cannot consume more bytes than currently reserved"
        }
        val nextActual = Math.addExact(actualBytes, actualGrowth)
        reservedBytes -= reservedConsumed
        actualBytes = nextActual
    }

    fun reconcile(actualBytes: Long) {
        require(actualBytes >= 0L) { "Actual bytes must be non-negative" }
        this.actualBytes = actualBytes
    }

    fun updateLimit(newLimitBytes: Long) {
        require(newLimitBytes >= 0L) { "Cache limit must be non-negative" }
        limitBytes = newLimitBytes
    }
}
