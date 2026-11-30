package clockharbor.claims

import clockharbor.calendar.checkedId
import clockharbor.journal.*

class Drain(
    private val journal: Journal,
    private val claims: Claims,
    private val clock: LogicalClock,
    private val afterBarrier: (Long) -> Unit = {},
) {
    fun close(requestId: String, waitMillis: Long, maxKeys: Int): DrainReport {
        checkedId(requestId, "drain request ID")
        require(waitMillis in 0..30_000) { "drain wait must be between 0 and 30000 ms" }
        require(maxKeys in 1..1000) { "invalid pending key cap" }
        val requested = journal.write { tx -> tx.beginDrain(requestId, clock.sample(tx)) }
        afterBarrier(requested)
        // The wait is measured on the monotonic scale, not the logical clock or the
        // wall clock: advancing scheduler time must never shorten it, and a wall
        // clock adjustment must never extend or cut it short.
        val deadline = clock.monotonicNanos() + waitMillis * 1_000_000
        var recoveryCursor: String? = null
        while (true) {
            val recovery = claims.reconcile(recoveryCursor, 128)
            recoveryCursor = if (recovery.more) recovery.next else null
            val snapshot = journal.read { tx ->
                val state = tx.drainState()
                val pending = tx.activeCount()
                DrainReport(
                    state, requested, pending, tx.activeClaims(null, maxKeys).map { it.key },
                    pending != 0L && clock.monotonicNanos() >= deadline && state.closed && state.epoch == requested,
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

    fun resume(expectedEpoch: Long): DrainState {
        require(expectedEpoch >= 0) { "negative expected drain epoch" }
        return journal.write { it.resumeDrain(expectedEpoch) }
    }
}
