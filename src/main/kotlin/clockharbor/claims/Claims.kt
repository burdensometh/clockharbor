package clockharbor.claims

import clockharbor.calendar.checkedId
import clockharbor.journal.*
import clockharbor.planner.Occurrence
import clockharbor.planner.OccurrenceKey
import clockharbor.planner.OccurrenceState
import java.util.UUID

class Claims(
    private val journal: Journal,
    private val effects: Effects,
    private val clock: LogicalClock,
) {
    fun acquire(worker: String, leaseMillis: Long): ClaimWork? {
        checkedId(worker, "worker ID")
        checkLease(leaseMillis)
        return journal.write { tx ->
            val logical = clock.sample(tx)
            val gate = tx.drainState()
            if (gate.closed) {
                return@write null
            }
            repeat(256) {
                val ready = tx.nextReady(logical)
                val expired = tx.nextExpired(logical)
                val target = earliest(ready, expired) ?: return@write null
                val prior = tx.currentClaim(target.key)
                val revision = checkNotNull(tx.revision(target.key.scheduleId, target.key.revision))
                check(target.compatible(revision)) { "occurrence does not match its revision" }

                if (target.attempts > 0) {
                    when (val evidence = witness(target, revision.draft.action)) {
                        is Evidence.Accepted -> {
                            finish(tx, target, prior, evidence.effect, logical, recovered = true)
                            return@repeat
                        }
                        Evidence.Conflict -> {
                            terminalFailure(tx, target, prior, "effect-conflict")
                            return@repeat
                        }
                        Evidence.Empty -> Unit
                    }
                }

                if (target.attempts >= revision.draft.retry.maxAttempts) {
                    terminalFailure(tx, target, prior, "attempt-limit")
                    return@repeat
                }
                val result = if (prior != null) {
                    tx.closeAttempt(prior, "expired")
                    tx.transition(target, OccurrenceState.READY, null, "lease-expired")
                    target.copy(state = OccurrenceState.READY)
                } else {
                    target
                }
                val claim = FireClaim(
                    result.key, result.attempts + 1, worker, UUID.randomUUID().toString(),
                    logical, logical + leaseMillis, gate.epoch,
                )
                tx.startAttempt(result, claim)
                return@write ClaimWork(
                    claim, result.copy(state = OccurrenceState.CLAIMED, attempts = claim.attempt, retryAt = null, failure = null),
                    revision,
                )
            }
            null
        }
    }

    fun authorize(key: OccurrenceKey, token: String): ClaimWork? {
        return withAuthorization(key, token) { it }
    }

    // Hold the main write lock while the effect ledger commits. This fixes a
    // single lock order and makes expiration exclusive with effect creation.
    fun <T> withAuthorization(key: OccurrenceKey, token: String, action: (ClaimWork) -> T): T? {
        return journal.write { tx ->
            val logical = clock.sample(tx)
            val claim = tx.currentClaim(key)?.takeIf { it.token == token && it.leaseUntil > logical } ?: return@write null
            val row = checkNotNull(tx.occurrence(key))
            require(row.state == OccurrenceState.CLAIMED) { "active token lacks a claimed occurrence" }
            val revision = checkNotNull(tx.revision(key.scheduleId, key.revision))
            action(ClaimWork(claim, row, revision))
        }
    }

    fun renew(key: OccurrenceKey, token: String, leaseMillis: Long): FireClaim? {
        checkLease(leaseMillis)
        return journal.write { tx ->
            val logical = clock.sample(tx)
            val current = tx.currentClaim(key)?.takeIf { it.token == token && it.leaseUntil > logical }
                ?: return@write null
            tx.renewAttempt(current, logical + leaseMillis)
        }
    }

    fun complete(key: OccurrenceKey, token: String, outcome: WorkOutcome): CompletionResult {
        return journal.write { tx ->
            val logical = clock.sample(tx)
            val current = tx.currentClaim(key)
            if (current == null || current.token != token || current.leaseUntil <= logical) {
                val old = tx.claimByToken(token)
                val recorded = tx.receipt(key)
                if (old?.key == key && old.closed == "fired" && recorded != null &&
                    outcome is WorkOutcome.Reported && recorded.effect.receiptId == outcome.receiptId
                ) {
                    return@write CompletionResult(Completion.FIRED, recorded)
                }
                return@write CompletionResult(Completion.FENCED, reason = "inactive-or-expired-claim")
            }

            val row = checkNotNull(tx.occurrence(key))
            val revision = checkNotNull(tx.revision(key.scheduleId, key.revision))
            when (val evidence = witness(row, revision.draft.action)) {
                is Evidence.Accepted -> {
                    if (outcome is WorkOutcome.Reported && outcome.receiptId != evidence.effect.receiptId) {
                        return@write CompletionResult(Completion.PENDING_EVIDENCE, reason = "receipt-id-mismatch")
                    }
                    val stored = finish(tx, row, current, evidence.effect, logical, recovered = false)
                    CompletionResult(Completion.FIRED, stored)
                }
                Evidence.Conflict -> CompletionResult(Completion.PENDING_EVIDENCE, reason = "effect-conflict")
                Evidence.Empty -> {
                    if (outcome is WorkOutcome.NoEffect) {
                        val reason = clippedReason(outcome.reason)
                        tx.closeAttempt(current, "no-effect:$reason")
                        if (row.attempts >= revision.draft.retry.maxAttempts) {
                            tx.transition(row, OccurrenceState.FAILED, null, reason)
                            CompletionResult(Completion.FAILED, reason = reason)
                        } else {
                            tx.transition(row, OccurrenceState.READY, revision.draft.retry.nextAt(logical, row.attempts), reason)
                            CompletionResult(Completion.RETRYABLE, reason = reason)
                        }
                    } else {
                        val reason = if (outcome is WorkOutcome.Uncertain) clippedReason(outcome.reason) else "missing-effect"
                        CompletionResult(Completion.PENDING_EVIDENCE, reason = reason)
                    }
                }
            }
        }
    }

    fun reconcile(after: String?, limit: Int): RecoveryPage {
        require(limit in 1..1000) { "invalid recovery limit" }
        after?.let(OccurrenceKey::parse)
        return journal.write { tx ->
            val logical = clock.sample(tx)
            val candidates = tx.activeClaims(after, limit + 1)
            val considered = candidates.take(limit)
            val receipts = buildList {
                for (claim in considered) {
                    val row = checkNotNull(tx.occurrence(claim.key))
                    val revision = checkNotNull(tx.revision(claim.key.scheduleId, claim.key.revision))
                    when (val evidence = witness(row, revision.draft.action)) {
                        is Evidence.Accepted -> add(finish(tx, row, claim, evidence.effect, logical, recovered = true))
                        Evidence.Conflict -> terminalFailure(tx, row, claim, "effect-conflict")
                        Evidence.Empty -> Unit
                    }
                }
            }
            RecoveryPage(considered.lastOrNull()?.key?.external(), considered.size, receipts, candidates.size > limit)
        }
    }

    private fun witness(row: Occurrence, action: clockharbor.calendar.ActionSpec): Evidence {
        val effect = effects.find(row.key) ?: return Evidence.Empty
        return if (effects.matches(effect, action, row.actionSha256)) Evidence.Accepted(effect) else Evidence.Conflict
    }

    private fun finish(
        tx: PlanTx,
        row: Occurrence,
        claim: FireClaim?,
        effect: EffectReceipt,
        logical: Long,
        recovered: Boolean,
    ): FireReceipt {
        check(row.attempts > 0) { "effect exists for a never-claimed occurrence" }
        if (claim != null) {
            tx.closeAttempt(claim, if (recovered) "effect-recovered" else "fired")
        }
        val receipt = tx.appendReceipt(row, effect, logical)
        tx.transition(row, OccurrenceState.FIRED, null, null)
        return receipt
    }

    private fun terminalFailure(tx: PlanTx, row: Occurrence, claim: FireClaim?, reason: String) {
        if (claim != null) {
            tx.closeAttempt(claim, reason)
        }
        tx.transition(row, OccurrenceState.FAILED, null, reason)
    }

    private fun earliest(a: Occurrence?, b: Occurrence?): Occurrence? {
        return when {
            a == null -> b
            b == null || a.order <= b.order -> a
            else -> b
        }
    }

    private fun checkLease(value: Long) {
        require(value in 100..300_000) { "lease duration must be 100 ms through 5 minutes" }
    }

    private fun clippedReason(value: String): String {
        return value.replace('\n', ' ').replace('\r', ' ').take(160).ifBlank { "execution-failed" }
    }

    private sealed interface Evidence {
        data object Empty : Evidence
        data object Conflict : Evidence
        data class Accepted(val effect: EffectReceipt) : Evidence
    }
}
