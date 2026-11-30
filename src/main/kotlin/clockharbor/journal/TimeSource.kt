package clockharbor.journal

/**
 * The three independent time roles used by ClockHarbor.
 *
 * [wallMillis] is the process wall clock. It supplies the hint sampled by the
 * durable logical clock and the real instant recorded when an effect commits.
 * A committed effect keeps that instant forever, so a later wall-clock
 * adjustment never rewrites history.
 *
 * [monotonicNanos] measures operational waits and process timeouts. It never
 * runs backward and is deliberately independent of logical time: advancing the
 * scheduler clock must not shorten a drain wait or a child-process timeout.
 *
 * The logical clock itself is the durable `clock_floor` persisted through
 * [PlanTx.sampleClamped] and masked for reads by [PlanTx.logicalNow]; see
 * `RuntimeState.now()` for the sampling contract.
 */
class TimeSource(
    val wallMillis: () -> Long = System::currentTimeMillis,
    val monotonicNanos: () -> Long = System::nanoTime,
) {
    companion object {
        val SYSTEM = TimeSource()
    }
}
