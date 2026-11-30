package clockharbor.service

import clockharbor.claims.DrainReport
import clockharbor.claims.DrainState
import clockharbor.claims.FireClaim
import clockharbor.claims.FireReceipt
import clockharbor.claims.PlanDrainReport
import clockharbor.claims.PlanDrainState
import clockharbor.claims.RecoveryPage
import clockharbor.claims.WorkOutcome
import clockharbor.executor.WorkerResult
import clockharbor.journal.*
import clockharbor.planner.Occurrence
import clockharbor.planner.OccurrenceKey
import clockharbor.planner.OccurrenceState
import clockharbor.planner.PreviewPage
import clockharbor.planner.SortKey
import clockharbor.planner.SweepProgress
import clockharbor.zones.ZoneKey
import clockharbor.zones.ZoneResolver
import com.google.gson.JsonObject

class Observations(private val journal: Journal) {
    fun status(): JsonObject {
        return journal.read { tx ->
            val counts = tx.stateCounts()
            record(
                "clockMode" to if (tx.manual()) "manual" else "wall",
                "logicalUtc" to V1Json.utc(tx.clockFloor()),
                "coveredUntil" to V1Json.utc(tx.coveredUntil()),
                "publication" to tx.publication(),
                "window" to tx.activeWindow()?.let(V1Json::window),
                "counts" to record(*OccurrenceState.entries.map { it.name to (counts[it] ?: 0) }.toTypedArray()),
                "activeClaims" to tx.activeCount(),
                "receiptsThrough" to tx.lastReceiptSequence(),
                "eventsThrough" to tx.eventHead(),
                "drain" to drainState(tx.drainState()),
                "planDrains" to records(tx.planDrainStates().map(::planDrainState)),
            )
        }
    }

    fun schedules(schedule: String?): JsonObject = journal.read { tx ->
        record("publication" to tx.publication(), "revisions" to records(tx.revisions(schedule).map(V1Json::revision)))
    }

    fun windows(limit: Int): JsonObject = journal.read { tx ->
        record("coveredUntil" to V1Json.utc(tx.coveredUntil()), "windows" to records(tx.recentWindows(limit).map(V1Json::window)))
    }

    fun occurrence(key: OccurrenceKey): JsonObject = journal.read { tx ->
        val row = requireNotNull(tx.occurrence(key)) { "unknown occurrence" }
        record(
            "occurrence" to V1Json.occurrence(row),
            "attempts" to records(tx.attempts(key).map(::claim)),
            "receipt" to tx.receipt(key)?.let { projectReceipt(tx, it, row, HashMap()) },
        )
    }

    fun occurrencePage(after: SortKey?, limit: Int, schedule: String?): JsonObject {
        require(limit in 1..1000) { "invalid occurrence page size" }
        require(schedule == null || after == null || after.occurrence.scheduleId == schedule) { "cursor uses another schedule" }
        return journal.read { tx ->
            val rows = tx.occurrences(after, limit + 1, schedule)
            val page = rows.take(limit)
            record(
                "rows" to records(page.map(V1Json::occurrence)),
                "next" to V1Json.cursor(page.lastOrNull()?.order), "more" to (rows.size > limit),
            )
        }
    }

    fun receiptPage(after: Long, through: Long?, limit: Int): JsonObject {
        require(limit in 1..1000 && after >= 0) { "invalid receipt page options" }
        return journal.read { tx ->
            val last = tx.lastReceiptSequence()
            val upper = through ?: last
            require(upper in after..last) { "receipt cursor lies outside its snapshot" }
            val rows = tx.receipts(after, upper, limit + 1)
            val page = rows.take(limit)
            val resolvers = HashMap<ZoneKey, ZoneResolver>()
            val projected = page.map { receipt ->
                val occurrence = checkNotNull(tx.occurrence(receipt.effect.key))
                projectReceipt(tx, receipt, occurrence, resolvers)
            }
            record(
                "rows" to records(projected), "next" to (page.lastOrNull()?.observed ?: after),
                "through" to upper, "more" to (rows.size > limit),
            )
        }
    }

    fun timeline(query: TimelineQuery): JsonObject {
        return journal.read { tx ->
            val page = tx.fireTimeline(query)
            val resolvers = HashMap<ZoneKey, ZoneResolver>()
            val rows = page.rows.map { receipt ->
                val row = checkNotNull(tx.occurrence(receipt.effect.key))
                projectReceipt(tx, receipt, row, resolvers)
            }
            record(
                "from" to V1Json.utc(query.from), "until" to V1Json.utc(query.until), "schedule" to query.schedule,
                "rows" to records(rows), "next" to firePosition(page.after), "through" to page.through, "more" to page.more,
            )
        }
    }

    private fun projectReceipt(
        tx: PlanTx,
        receipt: FireReceipt,
        row: Occurrence,
        resolvers: MutableMap<ZoneKey, ZoneResolver>,
    ): JsonObject {
        val draft = checkNotNull(tx.revision(row.key.scheduleId, row.key.revision)).draft
        val key = ZoneKey(draft.zoneId, draft.zoneVersion)
        val resolver = resolvers.getOrPut(key) { ZoneResolver(checkNotNull(tx.loadZone(key))) }
        val actual = runCatching { resolver.actualLabel(receipt.effect.firedAt).toString() }
        val due = checkNotNull(row.due)
        return receiptRecord(receipt).apply {
            addProperty("nominalLocal", row.key.nominal)
            addProperty("dueUtc", V1Json.utc(due))
            addProperty("dueLocal", resolver.actualLabel(due).toString())
            addProperty("zoneId", key.zoneId)
            addProperty("zoneVersion", key.version)
            addProperty("zoneSha256", draft.zoneSha256)
            addProperty("fold", row.key.fold)
            addProperty("decision", row.decision.name)
            if (actual.isSuccess) {
                addProperty("firedLocal", actual.getOrThrow())
            } else {
                addProperty("firedLocalReason", "outside-bound-zone-coverage")
            }
        }
    }
}

internal fun receiptRecord(receipt: FireReceipt): JsonObject {
    val effect = receipt.effect
    return record(
        "observed" to receipt.observed, "key" to effect.key.external(), "receiptId" to effect.receiptId,
        "actionSha256" to effect.actionSha256, "firedAtUtc" to V1Json.utc(effect.firedAt),
        "recordedAtLogicalUtc" to V1Json.utc(receipt.recordedAt), "subject" to effect.subject, "text" to effect.text,
    )
}

internal fun claim(claim: FireClaim): JsonObject = record(
    "attempt" to claim.attempt, "worker" to claim.worker, "acquiredAt" to V1Json.utc(claim.acquiredAt),
    "leaseUntil" to V1Json.utc(claim.leaseUntil), "drainEpoch" to claim.epoch, "closed" to claim.closed,
)

internal fun drainState(state: DrainState): JsonObject = record("epoch" to state.epoch, "closed" to state.closed)

internal fun planDrainState(state: PlanDrainState): JsonObject =
    record("schedule" to state.schedule, "epoch" to state.epoch, "closed" to state.closed)

internal fun drainReport(result: DrainReport): JsonObject = record(
    "state" to drainState(result.state), "requestedEpoch" to result.requestEpoch,
    "pending" to result.pending,
    "keys" to records(result.keys.map { com.google.gson.JsonPrimitive(it.external()) }),
    "timedOut" to result.timedOut,
)

internal fun planDrainReport(result: PlanDrainReport): JsonObject = record(
    "state" to planDrainState(result.state), "requestedEpoch" to result.requestEpoch,
    "pending" to result.pending,
    "keys" to records(result.keys.map { com.google.gson.JsonPrimitive(it.external()) }),
    "timedOut" to result.timedOut,
)

internal fun sweepProgress(progress: SweepProgress): JsonObject = record(
    "window" to progress.window?.let(V1Json::window), "pages" to progress.pages, "appended" to progress.appended,
    "coveredUntil" to V1Json.utc(progress.coveredUntil), "pendingWindow" to progress.pendingWindow,
)

internal fun previewPage(page: PreviewPage): JsonObject = record(
    "from" to V1Json.utc(page.from), "until" to V1Json.utc(page.until), "publication" to page.publication,
    "rows" to records(page.rows.map(V1Json::occurrence)), "more" to page.more, "next" to V1Json.cursor(page.cursor),
)

internal fun recoveryPage(page: RecoveryPage): JsonObject = record(
    "next" to page.next, "scanned" to page.scanned, "receipts" to records(page.receipts.map(::receiptRecord)), "more" to page.more,
)

internal fun workerResult(result: WorkerResult?): JsonObject {
    if (result == null) {
        return record("status" to "idle")
    }
    val outcome = when (val value = result.process.outcome) {
        is WorkOutcome.Reported -> "reported"
        is WorkOutcome.NoEffect -> value.reason
        is WorkOutcome.Uncertain -> value.reason
    }
    return record(
        "status" to result.completion.state, "key" to result.work.occurrence.key.external(),
        "claim" to claim(result.work.claim), "exitCode" to result.process.exitCode,
        "executionMillis" to result.process.runtimeMillis, "reported" to outcome,
        "receipt" to result.completion.receipt?.let(::receiptRecord), "reason" to result.completion.reason,
    )
}
