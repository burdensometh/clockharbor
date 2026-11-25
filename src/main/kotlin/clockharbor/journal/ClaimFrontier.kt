package clockharbor.journal

import clockharbor.executor.DispatchHint

fun PlanTx.dispatchHint(): DispatchHint {
    val time = clockFloor()
    val gate = drainState()
    if (gate.closed) {
        return DispatchHint(null, time, manual(), true)
    }
    val lease = db.one("SELECT min(lease_until) AS next FROM attempts WHERE closed IS NULL") { optionalLong("next") }
    val ready = db.one(
        """
        SELECT min(max(due,coalesce(retry_at,due))) AS next
        FROM occurrences WHERE state='READY'
        """,
    ) { optionalLong("next") }
    val next = when {
        lease == null -> ready
        ready == null -> lease
        else -> minOf(lease, ready)
    }
    return DispatchHint(next, time, manual(), false)
}
