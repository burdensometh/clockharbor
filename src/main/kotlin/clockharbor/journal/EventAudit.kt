package clockharbor.journal

import clockharbor.calendar.CivilTime
import clockharbor.calendar.checkedId
import clockharbor.calendar.isDigest
import clockharbor.planner.OccurrenceKey
import clockharbor.planner.OccurrenceState
import java.sql.Connection

internal object EventAudit {
    fun verify(db: Connection, floor: Long) {
        var next = 1L
        var previous = Long.MIN_VALUE
        db.createStatement().use { statement ->
            statement.executeQuery("SELECT * FROM events ORDER BY sequence").use { rows ->
                while (rows.next()) {
                    val event = eventRow(rows)
                    check(event.sequence == next) { "journal event cursor is not contiguous" }
                    check(event.logicalAt in previous..floor) { "journal event time moved backward or beyond its clock" }
                    verifyDetail(PlanTx(db), event)
                    previous = event.logicalAt
                    next++
                }
            }
        }
    }

    private fun verifyDetail(tx: PlanTx, event: JournalEvent) {
        val row = event.details
        when (event.kind) {
            JournalEventKind.REVISION_PUBLISHED -> {
                row.fields(setOf("revision", "publication", "effective", "zoneDigest"))
                val schedule = checkNotNull(event.schedule)
                val revision = checkNotNull(tx.revision(schedule, row.int("revision")))
                check(row.integer("publication") == revision.publication && row.integer("effective") == revision.effectiveAt)
                check(row.string("zoneDigest") == revision.draft.zoneSha256)
            }
            JournalEventKind.WINDOW_OPENED -> {
                row.fields(setOf("window", "from", "until", "asOf", "cutoff"))
                val window = window(tx, row.integer("window"))
                check(event.schedule == null && event.key == null)
                check(row.integer("from") == window.from && row.integer("until") == window.until &&
                    row.integer("asOf") == window.asOf && row.integer("cutoff") == window.cutoff
                ) { "window event differs from frozen window inputs" }
            }
            JournalEventKind.PAGE_COMMITTED -> {
                row.fields(setOf("window", "appended", "rowCount", "complete", "cursor", "cursorAnchor"))
                val window = window(tx, row.integer("window"))
                val count = row.integer("rowCount")
                check(event.schedule == null && event.key == null)
                check(row.integer("appended") in 0..512 && count in 0..window.rows)
                check(!row.bool("complete") || window.complete && count == window.rows)
                if (count == 0L) {
                    check(row.get("cursor").isJsonNull && row.get("cursorAnchor").isJsonNull)
                } else {
                    val key = OccurrenceKey.parse(row.string("cursor"))
                    val occurrence = checkNotNull(tx.occurrence(key))
                    check(occurrence.window == window.id && occurrence.anchor == row.integer("cursorAnchor"))
                }
            }
            JournalEventKind.BACKLOG_MERGED -> {
                row.fields(setOf("window", "representative", "representativeAnchor", "superseded"))
                val representative = OccurrenceKey.parse(row.string("representative"))
                check(event.schedule == representative.scheduleId && event.key == representative)
                val window = window(tx, row.integer("window"))
                val occurrence = checkNotNull(tx.occurrence(representative))
                check(occurrence.window == window.id && occurrence.anchor == row.integer("representativeAnchor"))
                check(occurrence.state != OccurrenceState.HELD && occurrence.state != OccurrenceState.SUPERSEDED)
                check(window.complete && occurrence.anchor < CivilTime.floorMinute(window.asOf))
                val superseded = tx.db.one(
                    "SELECT count(*) FROM occurrences WHERE window_id=? AND schedule=? AND superseded_by=?",
                    window.id, representative.scheduleId, representative.external(),
                ) { getLong(1) }
                check(superseded == row.integer("superseded") && superseded > 0)
            }
            JournalEventKind.CLAIM_GRANTED -> {
                row.fields(setOf("attempt", "worker", "leaseUntil", "epoch"))
                val claim = attempt(tx, event)
                check(row.string("worker") == claim.worker && row.integer("epoch") == claim.epoch)
                check(row.integer("leaseUntil") in claim.acquiredAt + 1..claim.leaseUntil)
            }
            JournalEventKind.CLAIM_RENEWED -> {
                row.fields(setOf("attempt", "leaseUntil"))
                val claim = attempt(tx, event)
                check(row.integer("leaseUntil") in claim.acquiredAt + 1..claim.leaseUntil)
            }
            JournalEventKind.CLAIM_CLOSED -> {
                row.fields(setOf("attempt", "reason"))
                val claim = attempt(tx, event)
                check(row.string("reason") == claim.closed) { "close reason differs from saved claim" }
            }
            JournalEventKind.EFFECT_RECORDED -> {
                row.fields(setOf("receipt", "observed", "firedAt"))
                val receipt = checkNotNull(tx.receipt(checkNotNull(event.key)))
                check(event.logicalAt == receipt.recordedAt && isDigest(row.string("receipt")))
                check(row.string("receipt") == receipt.effect.receiptId &&
                    row.integer("observed") == receipt.observed && row.integer("firedAt") == receipt.effect.firedAt)
            }
            JournalEventKind.DRAIN_CLOSED -> {
                row.fields(setOf("requestId", "epoch"))
                val request = checkedId(row.string("requestId"), "drain request ID")
                check(event.schedule == null && event.key == null)
                check(row.integer("epoch") == tx.drainedRequest(request))
            }
            JournalEventKind.DRAIN_RESUMED -> {
                row.fields(setOf("previousEpoch", "epoch"))
                val current = row.integer("epoch")
                check(event.schedule == null && event.key == null)
                check(current in 2..tx.drainState().epoch && row.integer("previousEpoch") == current - 1)
            }
        }
    }

    private fun window(tx: PlanTx, id: Long): clockharbor.planner.PlanWindow =
        checkNotNull(tx.db.one("SELECT * FROM windows WHERE id=?", id, read = ::windowRow))

    private fun attempt(tx: PlanTx, event: JournalEvent): clockharbor.claims.FireClaim {
        val key = checkNotNull(event.key)
        val generation = event.details.int("attempt")
        return checkNotNull(tx.db.one(
            "SELECT * FROM attempts WHERE occurrence_key=? AND attempt=?",
            key.external(), generation, read = ::claimRow,
        ))
    }
}
