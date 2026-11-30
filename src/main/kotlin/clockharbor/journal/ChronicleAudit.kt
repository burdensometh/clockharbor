package clockharbor.journal

import clockharbor.calendar.BacklogMerge
import clockharbor.calendar.CivilTime
import clockharbor.calendar.checkedId
import clockharbor.claims.EffectReceipt
import clockharbor.claims.FireReceipt
import clockharbor.planner.Occurrence
import clockharbor.planner.OccurrenceState
import clockharbor.planner.PlanWindow
import clockharbor.zones.ZoneKey
import clockharbor.zones.ZoneResolver
import clockharbor.zones.ZoneSnapshot
import java.sql.Connection

internal object ChronicleAudit {
    fun verify(main: Connection, ledger: Connection) {
        main.checkIntegrity()
        ledger.checkIntegrity()
        val tx = PlanTx(main)
        val floor = tx.clockFloor()
        requireRuntimeClock(floor)
        check(CivilTime.isMinute(tx.coveredUntil()) && tx.coveredUntil() <= CivilTime.endOfCurrentMinute(floor)) {
            "coverage exceeds logical clock"
        }
        tx.manual()
        val zones = main.query("SELECT * FROM zones", read = ::zoneRow).associateBy { ZoneKey(it.zoneId, it.version) }
        val revisions = verifyRevisions(tx, zones)
        val windows = verifyWindows(tx)
        val resolvers = zones.mapValues { ZoneResolver(it.value) }
        verifyOccurrences(main, revisions, windows, resolvers)
        verifyMergeClosure(main, revisions, windows)
        PlanClosure(zones).verify(tx, windows.values)
        verifyAttemptState(main, floor, tx.drainState().epoch)
        verifyEffects(main, ledger, revisions)
        EventAudit.verify(main, floor)
    }

    private fun verifyRevisions(
        tx: PlanTx,
        zones: Map<ZoneKey, ZoneSnapshot>,
    ): Map<Pair<String, Int>, clockharbor.calendar.Revision> {
        val rows = tx.revisions()
        check(rows.size.toLong() == tx.publication()) { "publication count differs from revisions" }
        check(rows.map { it.publication }.sorted().withIndex().all { (index, value) -> value == index.toLong() + 1 }) {
            "revision publication is not contiguous"
        }
        for ((_, history) in rows.groupBy { it.scheduleId }) {
            for ((index, revision) in history.withIndex()) {
                val binding = ZoneKey(revision.draft.zoneId, revision.draft.zoneVersion)
                val zone = checkNotNull(zones[binding]) { "unbound revision" }
                val prior = history.getOrNull(index - 1)
                check(zone.sha256 == revision.draft.zoneSha256 && zone.covers(revision.effectiveAt))
                check(revision.number == index + 1 &&
                    (prior == null || prior.effectiveAt < revision.effectiveAt && prior.publication < revision.publication)
                ) { "invalid revision sequence" }
            }
        }
        return rows.associateBy { it.scheduleId to it.number }
    }

    private fun verifyWindows(tx: PlanTx): Map<Long, PlanWindow> {
        val windows = tx.db.query("SELECT * FROM windows ORDER BY id", read = ::windowRow)
        for ((index, row) in windows.withIndex()) {
            val previous = windows.getOrNull(index - 1)
            check(row.cutoff <= tx.publication() && row.asOf <= tx.clockFloor()) { "window cutoff exceeds published history" }
            check(previous == null || previous.complete && previous.until == row.from &&
                previous.asOf <= row.asOf && previous.cutoff <= row.cutoff
            ) { "windows overlap, have a hole or disagree with publication" }
            val count = tx.db.one("SELECT count(*) FROM occurrences WHERE window_id=?", row.id) { getLong(1) }
            val terminal = tx.db.one(
                """
                SELECT * FROM occurrences WHERE window_id=?
                ORDER BY anchor DESC,schedule DESC,revision DESC,nominal DESC,fold DESC LIMIT 1
                """,
                row.id, read = ::occurrenceRow,
            )
            check(count == row.rows && row.cursor == terminal?.order) { "saved window cursor disagrees with durable rows" }
        }
        windows.lastOrNull()?.let { final ->
            check(tx.coveredUntil() == if (final.complete) final.until else final.from) {
                "saved covered frontier disagrees with last window"
            }
        }
        return windows.associateBy { it.id }
    }

    private fun verifyOccurrences(
        main: Connection,
        revisions: Map<Pair<String, Int>, clockharbor.calendar.Revision>,
        windows: Map<Long, PlanWindow>,
        resolvers: Map<ZoneKey, ZoneResolver>,
    ) {
        main.createStatement().use { statement ->
            statement.executeQuery("SELECT * FROM occurrences ORDER BY anchor,schedule,revision,nominal,fold").use { rows ->
                while (rows.next()) {
                    val record = occurrenceRow(rows)
                    verifyOccurrence(record, revisions, windows, resolvers)
                }
            }
        }
    }

    private fun verifyOccurrence(
        item: Occurrence,
        revisions: Map<Pair<String, Int>, clockharbor.calendar.Revision>,
        windows: Map<Long, PlanWindow>,
        resolvers: Map<ZoneKey, ZoneResolver>,
    ) {
        val revision = checkNotNull(revisions[item.key.scheduleId to item.key.revision])
        val window = checkNotNull(windows[item.window])
        val following = revisions[item.key.scheduleId to (item.key.revision + 1)]
        check(item.compatible(revision) && item.asOf == window.asOf && item.anchor in window.from until window.until)
        check(revision.publication <= window.cutoff && item.anchor >= revision.effectiveAt)
        check(following == null || following.publication > window.cutoff || item.anchor < following.effectiveAt) {
            "occurrence does not belong to the recorded revision"
        }
        val draft = revision.draft
        val resolver = checkNotNull(resolvers[ZoneKey(draft.zoneId, draft.zoneVersion)])
        val expected = resolver.resolve(CivilTime.label(item.key.nominal), draft.gapPolicy, draft.foldPolicy)
            .singleOrNull { it.ordinal == item.key.fold }
        check(expected != null && item.anchor == expected.anchor && item.due == expected.due &&
            item.offsetMinutes == expected.offsetMinutes && item.decision == expected.policy
        ) { "occurrence disagrees with bound zone rules" }
        val late = item.due?.let { draft.lateness.expired(it, window.asOf) } ?: false
        check((item.state == OccurrenceState.SKIPPED_LATE) == late) { "occurrence late decision differs from frozen cutoff" }
        check(item.attempts <= draft.retry.maxAttempts) { "occurrence attempt count exceeds revision retry policy" }
        check(item.retryAt == null || (item.state == OccurrenceState.READY && item.attempts > 0 && item.failure != null)) {
            "retry metadata disagrees with occurrence state"
        }
        val mergeCandidate = mergeCandidate(item, revision, window)
        when (item.state) {
            OccurrenceState.SKIPPED_GAP, OccurrenceState.SKIPPED_LATE -> {
                check(item.attempts == 0 && item.failure == null) { "skipped occurrence has dispatch history" }
            }
            OccurrenceState.HELD, OccurrenceState.SUPERSEDED -> {
                check(item.attempts == 0 && item.failure == null && item.retryAt == null) {
                    "merged occurrence has dispatch history"
                }
                check(mergeCandidate) { "merge state without a merge-enabled backlog anchor" }
                check((item.state == OccurrenceState.HELD) != window.complete) {
                    "merge state disagrees with window completion"
                }
            }
            OccurrenceState.CLAIMED, OccurrenceState.FIRED -> {
                check(item.attempts > 0 && item.failure == null) { "claim or fire lacks successful dispatch metadata" }
            }
            OccurrenceState.FAILED -> {
                check(item.attempts > 0 && item.failure != null) { "failed occurrence lacks attempt evidence" }
            }
            OccurrenceState.READY -> Unit
        }
        check(!mergeCandidate || window.complete || item.state == OccurrenceState.HELD) {
            "merge candidate escaped its window before completion"
        }
    }

    private fun mergeCandidate(
        item: Occurrence,
        revision: clockharbor.calendar.Revision,
        window: PlanWindow,
    ): Boolean {
        // Only runnable backlog is held for the merge; gap and lateness skips stay terminal.
        val due = item.due ?: return false
        return revision.draft.backlogMerge == BacklogMerge.LATEST &&
            item.anchor < CivilTime.floorMinute(window.asOf) &&
            !revision.draft.lateness.expired(due, window.asOf)
    }

    private fun verifyMergeClosure(
        main: Connection,
        revisions: Map<Pair<String, Int>, clockharbor.calendar.Revision>,
        windows: Map<Long, PlanWindow>,
    ) {
        for (window in windows.values) {
            val rows = main.query(
                "SELECT * FROM occurrences WHERE window_id=? ORDER BY anchor,schedule,revision,nominal,fold",
                window.id, read = ::occurrenceRow,
            )
            val groups = rows.filter { row ->
                mergeCandidate(row, checkNotNull(revisions[row.key.scheduleId to row.key.revision]), window)
            }.groupBy { it.key.scheduleId }
            for ((schedule, group) in groups) {
                if (!window.complete) {
                    check(group.all { it.state == OccurrenceState.HELD }) {
                        "unreleased merge backlog for $schedule in window ${window.id}"
                    }
                    continue
                }
                val representative = group.last()
                check(representative.state != OccurrenceState.HELD && representative.state != OccurrenceState.SUPERSEDED) {
                    "newest backlog row for $schedule in window ${window.id} is not its merge representative"
                }
                check(group.dropLast(1).all {
                    it.state == OccurrenceState.SUPERSEDED && it.supersededBy == representative.key
                }) {
                    "superseded rows for $schedule in window ${window.id} do not name their representative"
                }
            }
        }
    }

    private fun verifyAttemptState(main: Connection, floor: Long, drainEpoch: Long) {
        val bad = main.one(
            """
            SELECT o.occurrence_key
            FROM occurrences o
            LEFT JOIN (
                SELECT occurrence_key, count(*) AS n, max(attempt) AS latest, max(CASE WHEN closed IS NULL THEN attempt END) AS active
                FROM attempts GROUP BY occurrence_key
            ) a USING(occurrence_key)
            WHERE o.attempts<>coalesce(a.n,0) OR o.attempts<>coalesce(a.latest,0)
                OR (o.state='CLAIMED')<>(a.active IS NOT NULL) OR a.active<>a.latest
            LIMIT 1
            """,
        ) { getString(1) }
        check(bad == null) { "occurrence and attempt history disagree for $bad" }
        main.createStatement().use { statement ->
            statement.executeQuery("SELECT * FROM attempts").use { rows ->
                while (rows.next()) {
                    val claim = claimRow(rows)
                    check(claim.acquiredAt <= floor && claim.epoch <= drainEpoch) { "attempt lies outside durable clock or drain epoch" }
                }
            }
        }
        val requests = main.query("SELECT * FROM drain_requests") {
            checkedId(getString("request_id"), "drain request ID")
            getLong("epoch") to getLong("requested_at")
        }
        check(requests.all { (epoch, at) -> epoch in 1..drainEpoch && at <= floor }) { "invalid drain request history" }
    }

    private fun verifyEffects(
        main: Connection,
        ledger: Connection,
        revisions: Map<Pair<String, Int>, clockharbor.calendar.Revision>,
    ) {
        val bad = main.one(
            """
            SELECT o.occurrence_key FROM occurrences o LEFT JOIN receipts r USING(occurrence_key)
            WHERE (o.state='FIRED')<>(r.occurrence_key IS NOT NULL) LIMIT 1
            """,
        ) { getString(1) }
        check(bad == null) { "fired state does not match receipt state for $bad" }

        var count = 0L
        ledger.createStatement().use { statement ->
            statement.executeQuery("SELECT * FROM effects ORDER BY occurrence_key").use { rows ->
                while (rows.next()) {
                    val effect = effectRow(rows)
                    if (verifyEffect(main, effect, revisions)) {
                        count++
                    }
                }
            }
        }
        val expected = main.one("SELECT count(*) FROM receipts") { getLong(1) }
        check(expected == count) { "a journal receipt lacks its independent effect" }
    }

    private fun verifyEffect(
        main: Connection,
        effect: EffectReceipt,
        revisions: Map<Pair<String, Int>, clockharbor.calendar.Revision>,
    ): Boolean {
        val tx = PlanTx(main)
        val item = checkNotNull(tx.occurrence(effect.key)) { "effect lacks a journal occurrence" }
        check(item.attempts > 0 && item.state in setOf(OccurrenceState.READY, OccurrenceState.CLAIMED, OccurrenceState.FIRED)) {
            "effect is tied to an ineligible occurrence"
        }
        val revision = checkNotNull(revisions[effect.key.scheduleId to effect.key.revision])
        val action = revision.draft.action
        check(effect.receiptId == Effects.receiptID(effect.key, item.actionSha256) &&
            effect.actionSha256 == item.actionSha256 && effect.subject == action.subject && effect.text == action.text
        ) { "effect does not match bound action" }
        requireRuntimeClock(effect.firedAt)
        val observed: FireReceipt? = tx.receipt(effect.key)
        check(observed == null || observed.effect == effect && observed.recordedAt <= tx.clockFloor()) {
            "receipt differs from independent effect"
        }
        return observed != null
    }
}
