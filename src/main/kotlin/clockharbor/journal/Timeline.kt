package clockharbor.journal

import clockharbor.calendar.checkedId
import clockharbor.claims.FireReceipt

data class FirePosition(val firedAt: Long, val observed: Long) {
    init {
        requireRuntimeClock(firedAt)
        require(observed > 0) { "fire position must identify a receipt" }
    }
}

data class TimelineQuery(
    val from: Long,
    val until: Long,
    val schedule: String?,
    val limit: Int,
    val through: Long? = null,
    val after: FirePosition? = null,
) {
    init {
        requireRuntimeClock(from)
        requireRuntimeClock(until)
        require(until > from) { "timeline interval must be nonempty and half-open" }
        require(limit in 1..1000) { "timeline limit must be 1–1000" }
        schedule?.let { checkedId(it, "schedule") }
        require(through == null || through >= 0) { "invalid timeline observation boundary" }
        if (after != null) {
            require(through != null && after.observed <= through && after.firedAt in from until until) {
                "timeline cursor falls outside its observation or time bounds"
            }
        }
    }
}

data class TimelinePage(
    val rows: List<FireReceipt>,
    val through: Long,
    val after: FirePosition?,
    val more: Boolean,
)

fun PlanTx.fireTimeline(query: TimelineQuery): TimelinePage {
    val observed = lastReceiptSequence()
    val through = query.through ?: observed
    require(through <= observed) { "timeline observation boundary exceeds durable receipts" }
    if (query.schedule != null) {
        require(latestRevision(query.schedule) != null) { "unknown schedule ${query.schedule}" }
    }
    val conditions = mutableListOf("r.observed<=?", "r.fired_at>=?", "r.fired_at<?")
    val arguments = mutableListOf<Any?>(through, query.from, query.until)
    query.after?.let {
        conditions += "(r.fired_at,r.observed)>(?,?)"
        arguments += it.firedAt
        arguments += it.observed
    }
    query.schedule?.let {
        conditions += "o.schedule=?"
        arguments += it
    }
    arguments += query.limit + 1
    val matches = db.query(
        """
        SELECT r.* FROM receipts r JOIN occurrences o USING(occurrence_key)
        WHERE ${conditions.joinToString(" AND ")}
        ORDER BY r.fired_at,r.observed LIMIT ?
        """,
        *arguments.toTypedArray(), read = ::receiptRow,
    )
    val rows = matches.take(query.limit)
    val last = rows.lastOrNull()
    val next = last?.let { FirePosition(it.effect.firedAt, it.observed) } ?: query.after
    return TimelinePage(rows, through, next, matches.size > query.limit)
}
