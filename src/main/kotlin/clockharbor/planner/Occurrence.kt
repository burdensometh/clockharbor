package clockharbor.planner

import clockharbor.calendar.CivilTime
import clockharbor.calendar.Revision
import clockharbor.calendar.checkedId
import clockharbor.calendar.isDigest
import clockharbor.zones.Decision

enum class OccurrenceState { READY, CLAIMED, FIRED, FAILED, SKIPPED_GAP, SKIPPED_LATE, HELD, SUPERSEDED }

data class OccurrenceKey(val scheduleId: String, val revision: Int, val nominal: String, val fold: Int) {
    init {
        checkedId(scheduleId, "occurrence schedule")
        require(revision > 0 && fold in 0..1) { "invalid occurrence revision or fold" }
        CivilTime.label(nominal)
    }

    fun external(): String = "$scheduleId/$revision/$nominal/$fold"

    companion object {
        fun parse(value: String): OccurrenceKey {
            val fields = value.split('/')
            require(fields.size == 4) { "invalid occurrence key" }
            val revision = fields[1].toIntOrNull()
            val fold = fields[3].toIntOrNull()
            require(revision != null && fold != null) { "invalid occurrence key" }
            val parsed = OccurrenceKey(fields[0], revision, fields[2], fold)
            require(parsed.external() == value) { "noncanonical occurrence key" }
            return parsed
        }
    }
}

data class SortKey(val anchor: Long, val occurrence: OccurrenceKey) : Comparable<SortKey> {
    override fun compareTo(other: SortKey): Int {
        return compareValuesBy(
            this,
            other,
            { it.anchor },
            { it.occurrence.scheduleId },
            { it.occurrence.revision },
            { it.occurrence.nominal },
            { it.occurrence.fold },
        )
    }
}

data class Occurrence(
    val key: OccurrenceKey,
    val anchor: Long,
    val due: Long?,
    val offsetMinutes: Int?,
    val decision: Decision,
    val window: Long?,
    val asOf: Long,
    val actionSha256: String,
    val state: OccurrenceState,
    val attempts: Int = 0,
    val retryAt: Long? = null,
    val failure: String? = null,
    val supersededBy: OccurrenceKey? = null,
) {
    val order: SortKey get() = SortKey(anchor, key)

    init {
        require(CivilTime.isMinute(anchor)) { "occurrence anchor must align to a minute" }
        require(isDigest(actionSha256)) { "invalid occurrence action digest" }
        require(attempts in 0..16) { "invalid occurrence attempts" }
        require((due == null) == (decision == Decision.GAP_SKIP)) { "invalid gap anchor" }
        require(due == null || (due == anchor && offsetMinutes != null && offsetMinutes in -1080..1080)) {
            "inconsistent resolved instant or offset"
        }
        require((state == OccurrenceState.SKIPPED_GAP) == (decision == Decision.GAP_SKIP)) {
            "gap skip state and policy disagree"
        }
        require((key.fold == 1) == (decision == Decision.FOLD_LATE)) { "inconsistent fold ordinal" }
        require((state == OccurrenceState.SUPERSEDED) == (supersededBy != null)) {
            "superseded occurrence and its representative reference disagree"
        }
        require(supersededBy == null || (supersededBy.scheduleId == key.scheduleId && supersededBy != key)) {
            "occurrence representative must be a different occurrence of the same schedule"
        }
        require(
            state != OccurrenceState.HELD && state != OccurrenceState.SUPERSEDED ||
                (attempts == 0 && retryAt == null && failure == null)
        ) { "held or superseded occurrence carries dispatch history" }
    }

    fun compatible(revision: Revision): Boolean {
        return key.scheduleId == revision.scheduleId && key.revision == revision.number &&
            actionSha256 == revision.actionSha256 &&
            revision.draft.cron.matches(CivilTime.label(key.nominal))
    }
}

data class PlanWindow(
    val id: Long,
    val from: Long,
    val until: Long,
    val asOf: Long,
    val cutoff: Long,
    val cursor: SortKey?,
    val complete: Boolean = false,
    val rows: Long = 0,
) {
    init {
        require(id > 0 && cutoff >= 0 && rows >= 0) { "invalid planner window metadata" }
        require(CivilTime.isMinute(from) && CivilTime.isMinute(until) && from < until) {
            "invalid planner window bounds"
        }
        require(asOf >= until - clockharbor.calendar.MINUTE_MILLIS) { "window extends past sampled minute" }
        require(cursor == null || cursor.anchor in from until until) { "cursor outside planner window" }
        require((cursor == null) == (rows == 0L)) { "window progress and cursor disagree" }
    }
}
