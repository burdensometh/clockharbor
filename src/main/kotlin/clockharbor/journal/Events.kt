package clockharbor.journal

import clockharbor.calendar.checkedId
import clockharbor.planner.OccurrenceKey
import com.google.gson.JsonObject
import java.sql.ResultSet

enum class JournalEventKind {
    REVISION_PUBLISHED,
    WINDOW_OPENED,
    PAGE_COMMITTED,
    CLAIM_GRANTED,
    CLAIM_RENEWED,
    CLAIM_CLOSED,
    EFFECT_RECORDED,
    DRAIN_CLOSED,
    DRAIN_RESUMED,
    PLAN_DRAIN_CLOSED,
    PLAN_DRAIN_RESUMED,
}

data class JournalEvent(
    val sequence: Long,
    val logicalAt: Long,
    val kind: JournalEventKind,
    val schedule: String?,
    val key: OccurrenceKey?,
    val details: JsonObject,
) {
    init {
        require(sequence > 0) { "event sequence must be positive" }
        requireRuntimeClock(logicalAt)
        schedule?.let { checkedId(it, "event schedule") }
        require(key == null || key.scheduleId == schedule) { "event key belongs to a different schedule" }
    }
}

data class EventFilter(
    val after: Long = 0,
    val through: Long? = null,
    val limit: Int = 100,
    val kind: JournalEventKind? = null,
    val schedule: String? = null,
) {
    init {
        require(after >= 0 && (through == null || through >= after)) { "invalid journal event boundary" }
        require(limit in 1..1000) { "event page limit must be 1–1000" }
        schedule?.let { checkedId(it, "event schedule") }
    }
}

data class EventPage(
    val items: List<JournalEvent>,
    val next: Long,
    val through: Long,
    val more: Boolean,
)

fun PlanTx.appendEvent(
    kind: JournalEventKind,
    details: JsonObject,
    schedule: String? = null,
    key: OccurrenceKey? = null,
) {
    require(key == null || key.scheduleId == schedule) { "event schedule and occurrence disagree" }
    val encoded = details.toString()
    require(encoded.length <= 4096) { "journal event details exceed their bound" }
    check(db.update(
        "INSERT INTO events(logical_at,kind,schedule,occurrence_key,details) VALUES(?,?,?,?,?)",
        clockFloor(), kind.name, schedule, key?.external(), encoded,
    ) == 1)
}

fun PlanTx.eventHead(): Long =
    checkNotNull(db.one("SELECT coalesce(max(sequence),0) FROM events") { getLong(1) })

fun PlanTx.eventPage(filter: EventFilter): EventPage {
    val current = eventHead()
    val through = filter.through ?: current
    require(through <= current && filter.after <= through) { "event cursor is beyond the durable log" }

    val predicates = arrayListOf("sequence>?", "sequence<=?")
    val values = arrayListOf<Any?>(filter.after, through)
    if (filter.kind != null) {
        predicates += "kind=?"
        values += filter.kind.name
    }
    if (filter.schedule != null) {
        predicates += "schedule=?"
        values += filter.schedule
    }
    values += filter.limit + 1
    val scope = predicates.joinToString(" AND ")
    val rows = db.query("SELECT * FROM events WHERE $scope ORDER BY sequence LIMIT ?", *values.toTypedArray(), read = ::eventRow)
    val more = rows.size > filter.limit
    val items = rows.take(filter.limit)
    // A filtered reader can advance across nonmatching records at the end.
    val next = if (more) checkNotNull(items.lastOrNull()).sequence else through
    return EventPage(items, next, through, more)
}

internal fun eventRow(row: ResultSet): JournalEvent {
    val details = row.getString("details")
    check(details.length <= 4096) { "stored event details exceed their bound" }
    return JournalEvent(
        row.getLong("sequence"), row.getLong("logical_at"), JournalEventKind.valueOf(row.getString("kind")),
        row.getString("schedule"), row.getString("occurrence_key")?.let(OccurrenceKey::parse), V1Json.objectText(details),
    )
}
