package clockharbor.claims

import clockharbor.calendar.checkedId
import clockharbor.journal.*

class PlanDrain(
    private val journal: Journal,
    private val claims: Claims,
    private val now: () -> Long,
) {
    fun close(schedule: String, requestId: String, waitMillis: Long, maxKeys: Int): PlanDrainReport {
        checkedId(schedule, "schedule")
        checkedId(requestId, "plan drain request ID")
        require(waitMillis in 0..30_000) { "plan drain wait must be between 0 and 30000 ms" }
        require(maxKeys in 1..1000) { "invalid pending key cap" }
        val requested = journal.write { tx ->
            tx.beginPlanDrain(schedule, requestId, tx.sample(now()))
        }
        val deadline = System.nanoTime() + waitMillis * 1_000_000
        var recoveryCursor: String? = null
        while (true) {
            val recovery = claims.reconcile(recoveryCursor, 128)
            recoveryCursor = if (recovery.more) recovery.next else null
            val snapshot = journal.read { tx ->
                val state = tx.planDrainState(schedule)
                val pending = tx.activeCountForSchedule(schedule)
                PlanDrainReport(
                    state, requested, pending,
                    tx.activeClaimsForSchedule(schedule, null, maxKeys).map { it.key },
                    pending != 0L && System.nanoTime() >= deadline && state.closed && state.epoch == requested,
                )
            }
            if (snapshot.pending == 0L || snapshot.timedOut || !snapshot.state.closed || snapshot.state.epoch != requested) {
                return snapshot
            }
            if (!recovery.more) {
                Thread.sleep(10)
            }
        }
    }

    fun resume(schedule: String, expectedEpoch: Long): PlanDrainState {
        checkedId(schedule, "schedule")
        require(expectedEpoch >= 0) { "negative plan drain epoch" }
        return journal.write { it.resumePlanDrain(schedule, expectedEpoch) }
    }
}
