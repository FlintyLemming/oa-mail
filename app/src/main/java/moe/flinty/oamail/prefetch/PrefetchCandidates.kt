package moe.flinty.oamail.prefetch

import java.time.Instant
import java.time.temporal.ChronoUnit
import moe.flinty.oamail.cache.MIB
import moe.flinty.oamail.mail.MailSummary
import moe.flinty.oamail.state.PrefetchPolicy

class CandidateBudgetExceeded : RuntimeException("Prefetch candidate ID working-set budget exceeded")

const val CANDIDATE_ID_WORKING_SET_BUDGET_BYTES: Long = 32L * MIB

internal class CandidateSelector(
    now: Instant,
    private val policy: PrefetchPolicy,
    idBudgetBytes: Long = CANDIDATE_ID_WORKING_SET_BUDGET_BYTES,
) {
    init {
        require(policy.days > 0) { "Prefetch days must be positive" }
        require(policy.count > 0) { "Prefetch count must be positive" }
        require(idBudgetBytes >= 0L) { "idBudgetBytes must be non-negative" }
    }

    val cutoff: Instant = try {
        now.minus(policy.days.toLong(), ChronoUnit.DAYS)
    } catch (_: RuntimeException) {
        Instant.MIN
    }

    private val seen = HashSet<String>()
    private var remainingIdBudget: Long = idBudgetBytes

    var selectedCount: Int = 0
        private set

    var finished: Boolean = false
        private set

    enum class Decision {
        ACCEPT,
        SKIP,
        STOP,
    }

    fun offer(item: MailSummary): Decision {
        if (finished) return Decision.STOP
        val sentAt = item.sentAt ?: return Decision.SKIP
        if (sentAt.isBefore(cutoff)) {
            finished = true
            return Decision.STOP
        }
        if (item.key.id in seen) return Decision.SKIP
        val cost = try {
            Math.addExact(Math.multiplyExact(item.key.id.length.toLong(), 2L), 128L)
        } catch (_: ArithmeticException) {
            throw CandidateBudgetExceeded()
        }
        if (cost > remainingIdBudget) {
            throw CandidateBudgetExceeded()
        }
        remainingIdBudget -= cost
        seen.add(item.key.id)
        selectedCount++
        if (selectedCount == policy.count) {
            finished = true
        }
        return Decision.ACCEPT
    }
}

fun selectCandidates(
    items: Sequence<MailSummary>,
    now: Instant,
    policy: PrefetchPolicy,
): Sequence<MailSummary> = selectCandidates(
    items = items,
    now = now,
    policy = policy,
    idBudgetBytes = CANDIDATE_ID_WORKING_SET_BUDGET_BYTES,
)

internal fun selectCandidates(
    items: Sequence<MailSummary>,
    now: Instant,
    policy: PrefetchPolicy,
    idBudgetBytes: Long,
): Sequence<MailSummary> = sequence {
    val selector = CandidateSelector(now, policy, idBudgetBytes)
    for (item in items) {
        when (selector.offer(item)) {
            CandidateSelector.Decision.ACCEPT -> {
                yield(item)
                if (selector.finished) break
            }
            CandidateSelector.Decision.SKIP -> continue
            CandidateSelector.Decision.STOP -> break
        }
    }
}
