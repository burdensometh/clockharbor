package clockharbor.journal

import clockharbor.calendar.CivilTime
import clockharbor.planner.OccurrenceKey
import clockharbor.planner.OccurrenceState

data class PlanningLag(
    val observedThrough: Long,
    val expectedWindowUntil: Long,
    val missingMinutes: Long,
    val activeWindowRows: Long,
    val activeWindowAsOf: Long?,
)

data class DispatchSummary(
    val readyNow: Long,
    val waitingOnRetry: Long,
    val scheduledLater: Long,
    val firstReady: OccurrenceKey?,
    val nextRetry: Long?,
    val nextDue: Long?,
    val owned: Long,
    val expired: Long,
    val oldestActiveLeaseUntil: Long?,
)

data class OutcomeCount(val state: OccurrenceState, val count: Long, val firstAnchor: Long, val lastAnchor: Long)

data class WindowInspection(val id: Long, val outcomes: List<OutcomeCount>)

fun PlanTx.planningLag(): PlanningLag {
    val frontier = coveredUntil()
    val now = clockFloor()
    val expected = CivilTime.endOfCurrentMinute(now)
    val running = activeWindow()
    return PlanningLag(
        frontier, expected,
        (expected - frontier).coerceAtLeast(0) / clockharbor.calendar.MINUTE_MILLIS,
        running?.rows ?: 0,
        running?.asOf,
    )
}

fun PlanTx.dispatchSummary(schedule: String?): DispatchSummary {
    val clock = clockFloor()
    val ready = if (schedule == null) {
        db.one(
            """
            SELECT count(*) AS due_count,
                   min(CASE WHEN retry_at>? THEN retry_at END) AS next_retry,
                   min(CASE WHEN due>? THEN due END) AS next_due,
                   count(CASE WHEN due<=? AND (retry_at IS NULL OR retry_at<=?) THEN 1 END) AS ready_now,
                   count(CASE WHEN due<=? AND retry_at>? THEN 1 END) AS retry_wait,
                   count(CASE WHEN due>? THEN 1 END) AS due_wait
            FROM occurrences WHERE state='READY'
            """,
            clock, clock, clock, clock, clock, clock, clock, read = ::dispatchReadyRow,
        )
    } else {
        db.one(
            """
            SELECT count(*) AS due_count,
                   min(CASE WHEN retry_at>? THEN retry_at END) AS next_retry,
                   min(CASE WHEN due>? THEN due END) AS next_due,
                   count(CASE WHEN due<=? AND (retry_at IS NULL OR retry_at<=?) THEN 1 END) AS ready_now,
                   count(CASE WHEN due<=? AND retry_at>? THEN 1 END) AS retry_wait,
                   count(CASE WHEN due>? THEN 1 END) AS due_wait
            FROM occurrences WHERE state='READY' AND schedule=?
            """,
            clock, clock, clock, clock, clock, clock, clock, schedule, read = ::dispatchReadyRow,
        )
    }
    val values = checkNotNull(ready)
    check(values.count == values.now + values.retry + values.later)
    val first = if (schedule == null) {
        nextReady(clock)?.key
    } else {
        db.one(
            """
            SELECT o.occurrence_key FROM occurrences o
            WHERE o.state='READY' AND o.schedule=? AND o.due<=? AND (o.retry_at IS NULL OR o.retry_at<=?)
              AND (
                coalesce(json_extract(
                    (SELECT payload FROM revisions
                     WHERE schedule=o.schedule AND number=o.revision),
                    '$.execution'
                ), 'PARALLEL') = 'PARALLEL'
                OR NOT EXISTS (
                    SELECT 1 FROM attempts a
                    WHERE a.closed IS NULL AND a.occurrence_key LIKE o.schedule || '/%'
                )
              )
            ORDER BY o.due,o.schedule,o.revision,o.nominal,o.fold LIMIT 1
            """,
            schedule, clock, clock,
        ) { OccurrenceKey.parse(getString(1)) }
    }
    val active = if (schedule == null) {
        db.one(
            """
            SELECT count(*) AS owned, min(lease_until) AS oldest,
                   count(CASE WHEN lease_until<=? THEN 1 END) AS expired
            FROM attempts WHERE closed IS NULL
            """,
            clock, read = ::dispatchActiveRow,
        )
    } else {
        db.one(
            """
            SELECT count(*) AS owned, min(a.lease_until) AS oldest,
                   count(CASE WHEN a.lease_until<=? THEN 1 END) AS expired
            FROM attempts a JOIN occurrences o USING(occurrence_key)
            WHERE a.closed IS NULL AND o.schedule=?
            """,
            clock, schedule, read = ::dispatchActiveRow,
        )
    }
    val leases = checkNotNull(active)
    return DispatchSummary(
        values.now, values.retry, values.later, first,
        values.nextRetry, values.nextDue, leases.count, leases.expired, leases.oldest,
    )
}

fun PlanTx.windowInspection(id: Long): WindowInspection? {
    require(id > 0) { "invalid window ID" }
    val window = db.one("SELECT id FROM windows WHERE id=?", id) { getLong(1) } ?: return null
    val totals = db.query(
        """
        SELECT state, count(*) AS total, min(anchor) AS first_anchor, max(anchor) AS last_anchor
        FROM occurrences WHERE window_id=?
        GROUP BY state ORDER BY state
        """,
        id,
    ) {
        OutcomeCount(OccurrenceState.valueOf(getString("state")), getLong("total"), getLong("first_anchor"), getLong("last_anchor"))
    }
    return WindowInspection(window, totals)
}

private data class ReadyGroup(
    val now: Long,
    val retry: Long,
    val later: Long,
    val count: Long,
    val nextRetry: Long?,
    val nextDue: Long?,
)

private fun dispatchReadyRow(result: java.sql.ResultSet): ReadyGroup =
    ReadyGroup(
        result.getLong("ready_now"), result.getLong("retry_wait"), result.getLong("due_wait"), result.getLong("due_count"),
        result.optionalLong("next_retry"), result.optionalLong("next_due"),
    )

private data class ClaimGroup(val count: Long, val expired: Long, val oldest: Long?)

private fun dispatchActiveRow(result: java.sql.ResultSet): ClaimGroup =
    ClaimGroup(result.getLong("owned"), result.getLong("expired"), result.optionalLong("oldest"))
