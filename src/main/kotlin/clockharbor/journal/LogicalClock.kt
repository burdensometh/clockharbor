package clockharbor.journal

/**
 * The single durable logical clock contract shared by the planner tick, claim
 * and retry accounting and drain reporting.
 *
 * Every sampling reads [TimeSource.wallMillis] as a hint, but the persisted
 * `clock_floor` only ever moves forward (see [PlanTx.sampleClamped]). [now]
 * therefore never returns an instant below the durable floor: a wall-clock
 * rollback, or a state directory reopened on a machine whose clock is behind
 * what was already covered, cannot pull observed time backward.
 *
 * Manual deployments ignore the wall hint entirely; their floor advances only
 * through an explicit advance, and sampling inside a transaction simply holds
 * the current floor. [TimeSource.monotonicNanos] stays separate so operational
 * waits and process timeouts are measured on a monotonic scale and are never
 * shortened by advancing logical time.
 */
class LogicalClock(
    private val journal: Journal,
    val manual: Boolean,
    val source: TimeSource,
) {
    /** Wall hint for a fresh sample; manual time has no external hint. */
    private fun hint(): Long = if (manual) Long.MIN_VALUE else source.wallMillis()

    /**
     * Persist a fresh sample inside [tx] and return the resulting durable floor.
     * Automatic sampling ignores hints outside the scheduling domain and never
     * moves the floor backward.
     */
    fun sample(tx: PlanTx, hint: Long = hint()): Long = if (manual) tx.clockFloor() else tx.sampleClamped(hint)

    /**
     * Read the current logical instant without advancing it. The result is the
     * maximum of the durable floor and the wall hint, so it is monotonic.
     */
    fun now(): Long = journal.read { tx -> tx.logicalNow(hint()) }

    /** Monotonic scale for operational waits; independent of logical time. */
    fun monotonicNanos(): Long = source.monotonicNanos()
}
