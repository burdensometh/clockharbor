package clockharbor.journal

import clockharbor.claims.DrainState
import clockharbor.claims.FireClaim
import clockharbor.claims.EffectReceipt
import clockharbor.claims.FireReceipt
import clockharbor.claims.PlanDrainState
import clockharbor.planner.Occurrence
import clockharbor.planner.OccurrenceKey
import clockharbor.planner.OccurrenceState
import java.sql.ResultSet

fun PlanTx.closedPlanCount(): Long =
    closedPlanCountCache ?: checkNotNull(
        db.one("SELECT count(*) FROM plan_drains WHERE closed=1") { getLong(1) },
    ).also { closedPlanCountCache = it }

fun PlanTx.nextReady(now: Long): Occurrence? {
    if (closedPlanCount() == 0L) {
        return db.one(
            """
            SELECT * FROM occurrences
            WHERE state='READY' AND due<=? AND (retry_at IS NULL OR retry_at<=?)
            ORDER BY due,schedule,revision,nominal,fold LIMIT 1
            """,
            now, now, read = ::occurrenceRow,
        )
    }
    return db.one(
        """
        SELECT o.* FROM occurrences o
        LEFT JOIN plan_drains p ON p.schedule=o.schedule AND p.closed=1
        WHERE o.state='READY' AND o.due<=? AND (o.retry_at IS NULL OR o.retry_at<=?) AND p.schedule IS NULL
        ORDER BY o.due,o.schedule,o.revision,o.nominal,o.fold LIMIT 1
        """,
        now, now, read = ::occurrenceRow,
    )
}

fun PlanTx.nextExpired(now: Long): Occurrence? {
    if (closedPlanCount() == 0L) {
        return db.one(
            """
            SELECT o.* FROM attempts a
            JOIN occurrences o ON o.occurrence_key=a.occurrence_key
            WHERE a.closed IS NULL AND a.lease_until<=? AND o.state='CLAIMED'
            ORDER BY o.due,o.schedule,o.revision,o.nominal,o.fold LIMIT 1
            """,
            now, read = ::occurrenceRow,
        )
    }
    return db.one(
        """
        SELECT o.* FROM attempts a
        JOIN occurrences o ON o.occurrence_key=a.occurrence_key
        LEFT JOIN plan_drains p ON p.schedule=o.schedule AND p.closed=1
        WHERE a.closed IS NULL AND a.lease_until<=? AND o.state='CLAIMED' AND p.schedule IS NULL
        ORDER BY o.due,o.schedule,o.revision,o.nominal,o.fold LIMIT 1
        """,
        now, read = ::occurrenceRow,
    )
}

fun PlanTx.currentClaim(key: OccurrenceKey): FireClaim? {
    return db.one(
        "SELECT * FROM attempts WHERE occurrence_key=? AND closed IS NULL", key.external(), read = ::claimRow,
    )
}

fun PlanTx.claimByToken(token: String): FireClaim? {
    return db.one("SELECT * FROM attempts WHERE token=?", token, read = ::claimRow)
}

fun PlanTx.attempts(key: OccurrenceKey): List<FireClaim> {
    return db.query("SELECT * FROM attempts WHERE occurrence_key=? ORDER BY attempt", key.external(), read = ::claimRow)
}

fun PlanTx.activeClaims(after: String?, limit: Int): List<FireClaim> {
    require(limit in 1..1001) { "invalid active claim page size" }
    return db.query(
        "SELECT * FROM attempts WHERE closed IS NULL AND occurrence_key>? ORDER BY occurrence_key LIMIT ?",
        after ?: "", limit, read = ::claimRow,
    )
}

fun PlanTx.activeClaimsForSchedule(schedule: String, after: String?, limit: Int): List<FireClaim> {
    require(limit in 1..1001) { "invalid active claim page size" }
    return db.query(
        """
        SELECT a.* FROM attempts a
        JOIN occurrences o ON o.occurrence_key=a.occurrence_key
        WHERE a.closed IS NULL AND o.schedule=? AND a.occurrence_key>?
        ORDER BY a.occurrence_key LIMIT ?
        """,
        schedule, after ?: "", limit, read = ::claimRow,
    )
}

fun PlanTx.activeCount(): Long =
    checkNotNull(db.one("SELECT count(*) FROM attempts WHERE closed IS NULL") { getLong(1) })

fun PlanTx.activeCountForSchedule(schedule: String): Long =
    checkNotNull(
        db.one(
            """
            SELECT count(*) FROM attempts a JOIN occurrences o USING(occurrence_key)
            WHERE a.closed IS NULL AND o.schedule=?
            """,
            schedule,
        ) { getLong(1) },
    )

fun PlanTx.startAttempt(row: Occurrence, claim: FireClaim) {
    check(row.attempts + 1 == claim.attempt && row.key == claim.key && row.state == OccurrenceState.READY)
    check(db.update(
        """
        UPDATE occurrences SET state='CLAIMED',attempts=?,retry_at=NULL,failure=NULL
        WHERE occurrence_key=? AND state='READY' AND attempts=?
        """,
        claim.attempt, row.key.external(), row.attempts,
    ) == 1)
    check(db.update(
        "INSERT INTO attempts(occurrence_key,attempt,worker,token,acquired,lease_until,epoch) VALUES(?,?,?,?,?,?,?)",
        claim.key.external(), claim.attempt, claim.worker, claim.token, claim.acquiredAt, claim.leaseUntil, claim.epoch,
    ) == 1)
    appendEvent(
        JournalEventKind.CLAIM_GRANTED,
        record("attempt" to claim.attempt, "worker" to claim.worker, "leaseUntil" to claim.leaseUntil, "epoch" to claim.epoch),
        claim.key.scheduleId, claim.key,
    )
}

fun PlanTx.renewAttempt(claim: FireClaim, deadline: Long): FireClaim {
    val next = maxOf(deadline, claim.leaseUntil)
    if (next == claim.leaseUntil) {
        return claim
    }
    check(db.update(
        "UPDATE attempts SET lease_until=? WHERE token=? AND closed IS NULL AND lease_until=?",
        next, claim.token, claim.leaseUntil,
    ) == 1)
    appendEvent(
        JournalEventKind.CLAIM_RENEWED, record("attempt" to claim.attempt, "leaseUntil" to next),
        claim.key.scheduleId, claim.key,
    )
    return claim.copy(leaseUntil = next)
}

fun PlanTx.closeAttempt(claim: FireClaim, why: String) {
    check(db.update("UPDATE attempts SET closed=? WHERE token=? AND closed IS NULL", why, claim.token) == 1)
    appendEvent(
        JournalEventKind.CLAIM_CLOSED, record("attempt" to claim.attempt, "reason" to why),
        claim.key.scheduleId, claim.key,
    )
}

fun PlanTx.transition(row: Occurrence, to: OccurrenceState, retryAt: Long?, reason: String?) {
    check(row.state == OccurrenceState.CLAIMED || row.state == OccurrenceState.READY)
    check(db.update(
        """
        UPDATE occurrences SET state=?,retry_at=?,failure=?
        WHERE occurrence_key=? AND state=? AND attempts=?
        """,
        to.name, retryAt, reason, row.key.external(), row.state.name, row.attempts,
    ) == 1)
}

fun PlanTx.receipt(key: OccurrenceKey): FireReceipt? {
    return db.one(
        "SELECT * FROM receipts WHERE occurrence_key=?",
        key.external(), read = ::receiptRow,
    )
}

fun PlanTx.appendReceipt(occurrence: Occurrence, effect: EffectReceipt, now: Long): FireReceipt {
    check(occurrence.key == effect.key && occurrence.actionSha256 == effect.actionSha256)
    check(db.update(
        """
        INSERT INTO receipts(occurrence_key,receipt_id,action_digest,fired_at,recorded_at,subject,result_text)
        VALUES(?,?,?,?,?,?,?)
        """,
        effect.key.external(), effect.receiptId, effect.actionSha256, effect.firedAt, now, effect.subject, effect.text,
    ) == 1)
    val result = checkNotNull(receipt(effect.key))
    appendEvent(
        JournalEventKind.EFFECT_RECORDED,
        record("receipt" to effect.receiptId, "observed" to result.observed, "firedAt" to effect.firedAt),
        effect.key.scheduleId, effect.key,
    )
    return result
}

fun PlanTx.lastReceiptSequence(): Long =
    checkNotNull(db.one("SELECT coalesce(max(observed),0) FROM receipts") { getLong(1) })

fun PlanTx.receipts(after: Long, through: Long, limit: Int): List<FireReceipt> {
    require(after >= 0 && through >= after && limit in 1..1001) { "invalid receipt cursor bounds" }
    return db.query(
        """
        SELECT * FROM receipts
        WHERE observed>? AND observed<=? ORDER BY observed LIMIT ?
        """,
        after, through, limit, read = ::receiptRow,
    )
}

fun PlanTx.drainState(): DrainState =
    checkNotNull(db.one("SELECT drain_epoch,drain_closed FROM meta WHERE singleton=1") {
        DrainState(getLong(1), getBoolean(2))
    })

fun PlanTx.drainedRequest(requestId: String): Long? =
    db.one("SELECT epoch FROM drain_requests WHERE request_id=?", requestId) { getLong(1) }

fun PlanTx.beginDrain(requestId: String, now: Long): Long {
    drainedRequest(requestId)?.let { return it }
    val old = drainState()
    val epoch = if (old.closed) old.epoch else Math.addExact(old.epoch, 1L)
    check(db.update("UPDATE meta SET drain_epoch=?,drain_closed=1 WHERE singleton=1", epoch) == 1)
    db.update("INSERT INTO drain_requests VALUES(?,?,?)", requestId, epoch, now)
    appendEvent(JournalEventKind.DRAIN_CLOSED, record("requestId" to requestId, "epoch" to epoch))
    return epoch
}

fun PlanTx.resumeDrain(expected: Long): DrainState {
    val state = drainState()
    check(expected == state.epoch) { "drain epoch conflict: expected $expected, have ${state.epoch}" }
    if (!state.closed) {
        return state
    }
    val epoch = Math.addExact(state.epoch, 1L)
    db.update("UPDATE meta SET drain_epoch=?,drain_closed=0 WHERE singleton=1", epoch)
    appendEvent(JournalEventKind.DRAIN_RESUMED, record("previousEpoch" to state.epoch, "epoch" to epoch))
    return DrainState(epoch, false)
}

fun PlanTx.planDrainState(schedule: String): PlanDrainState {
    return db.one("SELECT epoch,closed FROM plan_drains WHERE schedule=?", schedule) {
        PlanDrainState(schedule, getLong(1), getBoolean(2))
    } ?: PlanDrainState(schedule, 0, false)
}

fun PlanTx.planDrainStates(): List<PlanDrainState> =
    db.query("SELECT schedule,epoch,closed FROM plan_drains ORDER BY schedule", read = ::planDrainRow)

fun PlanTx.planDrainedRequest(schedule: String, requestId: String): Long? =
    db.one(
        "SELECT epoch FROM plan_drain_requests WHERE schedule=? AND request_id=?",
        schedule, requestId,
    ) { getLong(1) }

fun PlanTx.beginPlanDrain(schedule: String, requestId: String, now: Long): Long {
    check(latestRevision(schedule) != null) { "unknown schedule $schedule" }
    planDrainedRequest(schedule, requestId)?.let { return it }
    val old = planDrainState(schedule)
    val epoch = if (old.closed) old.epoch else Math.addExact(old.epoch, 1L)
    db.update(
        """
        INSERT INTO plan_drains(schedule,epoch,closed) VALUES(?,?,1)
        ON CONFLICT(schedule) DO UPDATE SET epoch=excluded.epoch, closed=1
        """,
        schedule, epoch,
    )
    db.update("INSERT INTO plan_drain_requests VALUES(?,?,?,?)", schedule, requestId, epoch, now)
    appendEvent(
        JournalEventKind.PLAN_DRAIN_CLOSED,
        record("requestId" to requestId, "epoch" to epoch),
        schedule,
    )
    return epoch
}

fun PlanTx.resumePlanDrain(schedule: String, expected: Long): PlanDrainState {
    check(latestRevision(schedule) != null) { "unknown schedule $schedule" }
    val state = planDrainState(schedule)
    check(expected == state.epoch) { "plan drain epoch conflict: expected $expected, have ${state.epoch}" }
    if (!state.closed) {
        return state
    }
    val epoch = Math.addExact(state.epoch, 1L)
    db.update("UPDATE plan_drains SET epoch=?,closed=0 WHERE schedule=?", epoch, schedule)
    appendEvent(
        JournalEventKind.PLAN_DRAIN_RESUMED,
        record("previousEpoch" to state.epoch, "epoch" to epoch),
        schedule,
    )
    return PlanDrainState(schedule, epoch, false)
}

internal fun planDrainRow(row: ResultSet): PlanDrainState =
    PlanDrainState(row.getString("schedule"), row.getLong("epoch"), row.getBoolean("closed"))

internal fun claimRow(row: ResultSet): FireClaim {
    return FireClaim(
        OccurrenceKey.parse(row.getString("occurrence_key")), row.getInt("attempt"), row.getString("worker"),
        row.getString("token"), row.getLong("acquired"), row.getLong("lease_until"),
        row.getLong("epoch"), row.getString("closed"),
    )
}

internal fun receiptRow(row: ResultSet): FireReceipt {
    val effect = EffectReceipt(
        OccurrenceKey.parse(row.getString("occurrence_key")), row.getString("receipt_id"),
        row.getString("action_digest"), row.getLong("fired_at"), row.getString("subject"), row.getString("result_text"),
    )
    return FireReceipt(row.getLong("observed"), effect, row.getLong("recorded_at"))
}
