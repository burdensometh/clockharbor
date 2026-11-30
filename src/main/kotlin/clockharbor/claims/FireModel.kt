package clockharbor.claims

import clockharbor.calendar.Revision
import clockharbor.calendar.checkedId
import clockharbor.calendar.isDigest
import clockharbor.planner.Occurrence
import clockharbor.planner.OccurrenceKey
import java.util.UUID

data class FireClaim(
    val key: OccurrenceKey,
    val attempt: Int,
    val worker: String,
    val token: String,
    val acquiredAt: Long,
    val leaseUntil: Long,
    val epoch: Long,
    val closed: String? = null,
) {
    init {
        require(attempt in 1..16 && epoch >= 0 && leaseUntil > acquiredAt) { "invalid fire claim" }
        checkedId(worker, "worker ID")
        require(UUID.fromString(token).toString() == token) { "invalid claim token" }
    }
}

data class ClaimWork(val claim: FireClaim, val occurrence: Occurrence, val revision: Revision) {
    init {
        require(claim.key == occurrence.key && occurrence.compatible(revision)) { "inconsistent claimed work" }
    }
}

data class EffectReceipt(
    val key: OccurrenceKey,
    val receiptId: String,
    val actionSha256: String,
    val firedAt: Long,
    val subject: String,
    val text: String,
) {
    init {
        require(isDigest(receiptId) && isDigest(actionSha256)) { "invalid effect identity" }
        checkedId(subject, "effect subject")
    }
}

data class FireReceipt(val observed: Long, val effect: EffectReceipt, val recordedAt: Long) {
    init {
        require(observed > 0) { "invalid receipt observation sequence" }
    }
}

sealed interface WorkOutcome {
    data class Reported(val receiptId: String) : WorkOutcome
    data class NoEffect(val reason: String) : WorkOutcome
    data class Uncertain(val reason: String) : WorkOutcome
}

enum class Completion {
    FIRED,
    RETRYABLE,
    FAILED,
    PENDING_EVIDENCE,
    FENCED,
}

data class CompletionResult(val state: Completion, val receipt: FireReceipt? = null, val reason: String? = null)

data class RecoveryPage(
    val next: String?,
    val scanned: Int,
    val receipts: List<FireReceipt>,
    val more: Boolean,
)

data class DrainState(val epoch: Long, val closed: Boolean)

data class DrainReport(
    val state: DrainState,
    val requestEpoch: Long,
    val pending: Long,
    val keys: List<OccurrenceKey>,
    val timedOut: Boolean,
)

data class PlanDrainState(val schedule: String, val epoch: Long, val closed: Boolean)

data class PlanDrainReport(
    val state: PlanDrainState,
    val requestEpoch: Long,
    val pending: Long,
    val keys: List<OccurrenceKey>,
    val timedOut: Boolean,
)
