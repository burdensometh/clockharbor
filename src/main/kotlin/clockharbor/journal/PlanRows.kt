package clockharbor.journal

import clockharbor.calendar.CivilTime
import clockharbor.calendar.Revision
import clockharbor.calendar.RevisionDraft
import clockharbor.calendar.RevisionSlice
import clockharbor.planner.Occurrence
import clockharbor.planner.OccurrenceKey
import clockharbor.planner.OccurrenceState
import clockharbor.planner.PlanWindow
import clockharbor.planner.SortKey
import clockharbor.zones.Decision
import java.sql.ResultSet

fun PlanTx.latestRevision(schedule: String): Revision? {
    return db.one(
        "SELECT * FROM revisions WHERE schedule=? ORDER BY number DESC LIMIT 1",
        schedule, read = ::revisionRow,
    )
}

fun PlanTx.revision(schedule: String, number: Int): Revision? {
    return db.one(
        "SELECT * FROM revisions WHERE schedule=? AND number=?",
        schedule, number, read = ::revisionRow,
    )
}

fun PlanTx.insertRevision(draft: RevisionDraft, number: Int): Revision {
    val sequence = Math.addExact(publication(), 1L)
    val revision = Revision(draft, number, sequence, V1Json.actionDigest(draft.action))
    db.update(
        """
        INSERT INTO revisions(schedule,number,effective,publication,zone_id,zone_version,zone_digest,action_digest,payload)
        VALUES (?,?,?,?,?,?,?,?,?)
        """,
        draft.scheduleId, number, draft.effectiveAt, sequence, draft.zoneId, draft.zoneVersion,
        draft.zoneSha256, revision.actionSha256, V1Json.draft(draft).toString(),
    )
    check(db.update("UPDATE meta SET publication=? WHERE singleton=1", sequence) == 1)
    appendEvent(
        JournalEventKind.REVISION_PUBLISHED,
        record("revision" to number, "publication" to sequence, "effective" to draft.effectiveAt, "zoneDigest" to draft.zoneSha256),
        draft.scheduleId,
    )
    return revision
}

fun PlanTx.revisions(schedule: String? = null): List<Revision> {
    val sql = "SELECT * FROM revisions " + (if (schedule == null) "" else "WHERE schedule=? ") +
        "ORDER BY schedule,number"
    return if (schedule == null) db.query(sql, read = ::revisionRow) else db.query(sql, schedule, read = ::revisionRow)
}

fun PlanTx.revisionSlices(from: Long, until: Long, cutoff: Long, schedule: String? = null): List<RevisionSlice> {
    val sql = """
        SELECT * FROM revisions
        WHERE effective<? AND publication<=? ${if (schedule != null) "AND schedule=?" else ""}
        ORDER BY schedule,effective
    """
    val rows = if (schedule == null) {
        db.query(sql, until, cutoff, read = ::revisionRow)
    } else {
        db.query(sql, until, cutoff, schedule, read = ::revisionRow)
    }
    return buildList {
        for ((index, revision) in rows.withIndex()) {
            val successor = rows.getOrNull(index + 1)?.takeIf { it.scheduleId == revision.scheduleId }
            val end = successor?.effectiveAt ?: until
            if (end > from) {
                add(RevisionSlice(revision, maxOf(from, revision.effectiveAt), end))
            }
        }
    }
}

internal fun revisionRow(row: ResultSet): Revision {
    val draft = V1Json.readDraft(V1Json.objectText(row.getString("payload")))
    val revision = Revision(draft, row.getInt("number"), row.getLong("publication"), row.getString("action_digest"))
    check(draft.expectedRevision + 1 == revision.number &&
        draft.scheduleId == row.getString("schedule") &&
        draft.effectiveAt == row.getLong("effective") &&
        draft.zoneId == row.getString("zone_id") &&
        draft.zoneVersion == row.getString("zone_version") &&
        draft.zoneSha256 == row.getString("zone_digest") &&
        V1Json.actionDigest(draft.action) == revision.actionSha256
    ) { "revision payload does not match stored fields" }
    return revision
}

fun PlanTx.activeWindow(): PlanWindow? =
    db.one("SELECT * FROM windows WHERE complete=0", read = ::windowRow)

fun PlanTx.recentWindows(limit: Int): List<PlanWindow> {
    require(limit in 1..1000) { "invalid window limit" }
    return db.query("SELECT * FROM windows ORDER BY id DESC LIMIT ?", limit, read = ::windowRow)
}

fun PlanTx.openWindow(now: Long): PlanWindow? {
    val logical = sample(now)
    activeWindow()?.let { return it }
    val begin = coveredUntil()
    val end = CivilTime.endOfCurrentMinute(logical)
    if (begin >= end) {
        return null
    }
    db.update(
        """
        INSERT INTO windows(from_utc,until_utc,as_of,cutoff,cursor_anchor,cursor_key,rows_count,complete)
        VALUES (?,?,?,?,NULL,NULL,0,0)
        """,
        begin, end, logical, publication(),
    )
    val opened = checkNotNull(activeWindow())
    appendEvent(
        JournalEventKind.WINDOW_OPENED,
        record("window" to opened.id, "from" to opened.from, "until" to opened.until, "asOf" to opened.asOf, "cutoff" to opened.cutoff),
    )
    return opened
}

fun PlanTx.commitPage(window: PlanWindow, items: List<Occurrence>, complete: Boolean): PlanWindow {
    check(activeWindow() == window && coveredUntil() == window.from) { "planner window changed before page commit" }
    check(items.isNotEmpty() || complete) { "only a complete page may be empty" }
    var cursor = window.cursor
    for (item in items) {
        check(item.window == window.id && item.asOf == window.asOf && item.anchor in window.from until window.until) {
            "occurrence was prepared for a different window"
        }
        check(cursor == null || item.order > cursor) { "planner page is not in strictly increasing order" }
        insertOccurrence(item)
        cursor = item.order
    }
    val count = Math.addExact(window.rows, items.size.toLong())
    check(db.update(
        "UPDATE windows SET cursor_anchor=?,cursor_key=?,rows_count=?,complete=? WHERE id=? AND complete=0",
        cursor?.anchor, cursor?.occurrence?.external(), count, complete, window.id,
    ) == 1)
    if (complete) {
        check(db.update("UPDATE meta SET covered_until=? WHERE covered_until=?", window.until, window.from) == 1)
    }
    appendEvent(
        JournalEventKind.PAGE_COMMITTED,
        record(
            "window" to window.id, "appended" to items.size, "rowCount" to count, "complete" to complete,
            "cursor" to cursor?.occurrence?.external(), "cursorAnchor" to cursor?.anchor,
        ),
    )
    if (complete) {
        applyBacklogMerge(window)
    }
    return window.copy(cursor = cursor, complete = complete, rows = count)
}

/**
 * Releases the held downtime backlog of a just-completed window. For every schedule the newest
 * held occurrence in frozen occurrence order becomes ready as the representative; every earlier
 * held occurrence of the same schedule is marked superseded by that representative. The merge is
 * a pure function of the durable window rows, so an interrupted sweep reaches the same
 * representative after a reopen. Held rows never left the READY state visible to workers, so no
 * claim can have observed them before this point.
 */
private fun PlanTx.applyBacklogMerge(window: PlanWindow) {
    val schedules = db.query(
        "SELECT DISTINCT schedule FROM occurrences WHERE window_id=? AND state='HELD' ORDER BY schedule",
        window.id,
    ) { getString(1) }
    for (schedule in schedules) {
        val held = db.query(
            """
            SELECT * FROM occurrences
            WHERE window_id=? AND schedule=? AND state='HELD'
            ORDER BY anchor,revision,nominal,fold
            """,
            window.id, schedule, read = ::occurrenceRow,
        )
        val representative = held.last()
        check(db.update(
            "UPDATE occurrences SET state='READY' WHERE occurrence_key=? AND state='HELD'",
            representative.key.external(),
        ) == 1)
        for (item in held.dropLast(1)) {
            check(db.update(
                "UPDATE occurrences SET state='SUPERSEDED',superseded_by=? WHERE occurrence_key=? AND state='HELD'",
                representative.key.external(), item.key.external(),
            ) == 1)
        }
        if (held.size > 1) {
            appendEvent(
                JournalEventKind.BACKLOG_MERGED,
                record(
                    "window" to window.id,
                    "representative" to representative.key.external(),
                    "representativeAnchor" to representative.anchor,
                    "superseded" to held.size - 1,
                ),
                schedule, representative.key,
            )
        }
    }
}

private fun PlanTx.insertOccurrence(row: Occurrence) {
    check(db.update(
        """
        INSERT INTO occurrences(
            occurrence_key,schedule,revision,nominal,fold,anchor,due,offset_minutes,decision,window_id,
            as_of,action_digest,state,attempts,retry_at,failure,superseded_by
        ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
        """,
        row.key.external(), row.key.scheduleId, row.key.revision, row.key.nominal, row.key.fold, row.anchor,
        row.due, row.offsetMinutes, row.decision.name, row.window, row.asOf, row.actionSha256,
        row.state.name, row.attempts, row.retryAt, row.failure, row.supersededBy?.external(),
    ) == 1)
}

fun PlanTx.occurrence(key: OccurrenceKey): Occurrence? {
    return db.one(
        "SELECT * FROM occurrences WHERE occurrence_key=?", key.external(), read = ::occurrenceRow,
    )
}

fun PlanTx.occurrences(after: SortKey?, limit: Int, schedule: String? = null): List<Occurrence> {
    require(limit in 1..2000) { "invalid occurrence limit" }
    val conditions = mutableListOf("1=1")
    val args = mutableListOf<Any?>()
    if (schedule != null) {
        conditions += "schedule=?"
        args += schedule
    }
    if (after != null) {
        conditions += "(anchor,schedule,revision,nominal,fold)>(?,?,?,?,?)"
        args.addAll(listOf(after.anchor, after.occurrence.scheduleId, after.occurrence.revision, after.occurrence.nominal, after.occurrence.fold))
    }
    args += limit
    val where = conditions.joinToString(" AND ")
    return db.query(
        "SELECT * FROM occurrences WHERE $where ORDER BY anchor,schedule,revision,nominal,fold LIMIT ?",
        *args.toTypedArray(), read = ::occurrenceRow,
    )
}

fun PlanTx.stateCounts(): Map<OccurrenceState, Long> {
    return db.query("SELECT state,count(*) AS total FROM occurrences GROUP BY state") {
        OccurrenceState.valueOf(getString("state")) to getLong("total")
    }.toMap()
}

internal fun occurrenceRow(row: ResultSet): Occurrence {
    val key = OccurrenceKey(row.getString("schedule"), row.getInt("revision"), row.getString("nominal"), row.getInt("fold"))
    check(row.getString("occurrence_key") == key.external()) { "stored occurrence key mismatch" }
    return Occurrence(
        key, row.getLong("anchor"), row.optionalLong("due"), row.optionalInt("offset_minutes"),
        Decision.valueOf(row.getString("decision")), row.getLong("window_id"), row.getLong("as_of"),
        row.getString("action_digest"), OccurrenceState.valueOf(row.getString("state")), row.getInt("attempts"),
        row.optionalLong("retry_at"), row.getString("failure"),
        row.getString("superseded_by")?.let(OccurrenceKey::parse),
    )
}

internal fun windowRow(row: ResultSet): PlanWindow {
    val cursor = row.getString("cursor_key")?.let { raw ->
        SortKey(row.getLong("cursor_anchor"), OccurrenceKey.parse(raw))
    }
    return PlanWindow(
        row.getLong("id"), row.getLong("from_utc"), row.getLong("until_utc"), row.getLong("as_of"),
        row.getLong("cutoff"), cursor, row.getBoolean("complete"), row.getLong("rows_count"),
    )
}
