package clockharbor.journal

import clockharbor.calendar.ActionSpec
import clockharbor.calendar.CivilTime
import clockharbor.calendar.Cron
import clockharbor.calendar.FoldPolicy
import clockharbor.calendar.GapPolicy
import clockharbor.calendar.Lateness
import clockharbor.calendar.LatenessMode
import clockharbor.calendar.MAX_EXPLICIT_MINUTES
import clockharbor.calendar.RetryPolicy
import clockharbor.calendar.Revision
import clockharbor.calendar.RevisionDraft
import clockharbor.planner.Occurrence
import clockharbor.planner.PlanWindow
import clockharbor.planner.SortKey
import clockharbor.zones.Digest
import clockharbor.zones.Transition
import clockharbor.zones.ZoneSnapshot
import com.google.gson.JsonObject
import java.time.Instant
import java.time.LocalDateTime

object V1Json {
    fun objectText(text: String): JsonObject = RecordJson.parse(text).objectValue()
    fun utc(value: Long): String = Instant.ofEpochMilli(value).toString()

    fun readZone(obj: JsonObject): ZoneSnapshot {
        obj.fields(
            setOf("format", "zoneId", "version", "from", "until", "initialOffsetMinutes", "transitions"),
            setOf("sha256"),
        )
        require(obj.string("format") == "clockharbor-zone-v1") { "unsupported zone format" }
        val transitions = obj.array("transitions")
        require(transitions.size() <= 512) { "zone snapshot exceeds 512 transitions" }
        val snapshot = ZoneSnapshot(
            obj.string("zoneId"),
            obj.string("version"),
            CivilTime.minute(obj.string("from")),
            CivilTime.minute(obj.string("until")),
            obj.int("initialOffsetMinutes"),
            transitions.map { element ->
                val row = element.objectValue().fields(setOf("at", "offsetMinutes"))
                Transition(CivilTime.minute(row.string("at")), row.int("offsetMinutes"))
            },
        )
        if (obj.has("sha256")) {
            require(obj.string("sha256") == snapshot.sha256) { "zone digest differs from canonical content" }
        }
        return snapshot
    }

    fun zone(snapshot: ZoneSnapshot): JsonObject {
        return record(
            "format" to "clockharbor-zone-v1",
            "zoneId" to snapshot.zoneId,
            "version" to snapshot.version,
            "from" to utc(snapshot.from),
            "until" to utc(snapshot.until),
            "initialOffsetMinutes" to snapshot.initialOffsetMinutes,
            "transitions" to records(snapshot.transitions.map { record("at" to utc(it.at), "offsetMinutes" to it.offsetMinutes) }),
            "sha256" to snapshot.sha256,
        )
    }

    fun readDraft(obj: JsonObject): RevisionDraft {
        obj.fields(
            setOf(
                "scheduleId", "expectedRevision", "effectiveAt", "cron", "zoneId", "zoneVersion",
                "zoneSha256", "gapPolicy", "foldPolicy", "lateness", "action", "retry",
            ),
            setOf("explicitMinutes"),
        )
        val late = obj.obj("lateness").fields(setOf("mode", "maxAgeMillis"))
        val retry = obj.obj("retry").fields(setOf("maxAttempts", "delayMillis"))
        return RevisionDraft(
            obj.string("scheduleId"), obj.int("expectedRevision"), CivilTime.minute(obj.string("effectiveAt")),
            Cron.compile(obj.string("cron")), obj.string("zoneId"), obj.string("zoneVersion"), obj.string("zoneSha256"),
            obj.choice<GapPolicy>("gapPolicy"), obj.choice<FoldPolicy>("foldPolicy"),
            Lateness(late.choice<LatenessMode>("mode"), late.integer("maxAgeMillis")), readAction(obj.obj("action")),
            RetryPolicy(retry.int("maxAttempts"), retry.integer("delayMillis")), readExplicit(obj),
        )
    }

    private fun readExplicit(obj: JsonObject): List<LocalDateTime> {
        val array = if (obj.has("explicitMinutes")) obj.array("explicitMinutes") else return emptyList()
        require(array.size() <= MAX_EXPLICIT_MINUTES) { "revision exceeds $MAX_EXPLICIT_MINUTES explicit minutes" }
        return array.map { CivilTime.label(it.asString) }
    }

    fun draft(draft: RevisionDraft): JsonObject {
        return record(
            "scheduleId" to draft.scheduleId, "expectedRevision" to draft.expectedRevision,
            "effectiveAt" to utc(draft.effectiveAt), "cron" to draft.cron.expression,
            "zoneId" to draft.zoneId, "zoneVersion" to draft.zoneVersion, "zoneSha256" to draft.zoneSha256,
            "gapPolicy" to draft.gapPolicy, "foldPolicy" to draft.foldPolicy,
            "lateness" to record("mode" to draft.lateness.mode, "maxAgeMillis" to draft.lateness.maxAgeMillis),
            "action" to action(draft.action),
            "retry" to record("maxAttempts" to draft.retry.maxAttempts, "delayMillis" to draft.retry.delayMillis),
            "explicitMinutes" to records(draft.explicitMinutes.map { com.google.gson.JsonPrimitive(CivilTime.format(it)) }),
        )
    }

    fun revision(revision: Revision): JsonObject {
        return draft(revision.draft).apply {
            addProperty("revision", revision.number)
            addProperty("publication", revision.publication)
            addProperty("actionSha256", revision.actionSha256)
        }
    }

    fun action(value: ActionSpec): JsonObject {
        return record("id" to value.id, "subject" to value.subject, "text" to value.text)
    }

    fun actionDigest(value: ActionSpec): String = Digest.text(action(value).toString())

    fun readAction(obj: JsonObject): ActionSpec {
        obj.fields(setOf("id", "subject", "text"))
        return ActionSpec(obj.string("id"), obj.string("subject"), obj.string("text"))
    }

    fun occurrence(row: Occurrence): JsonObject {
        return record(
            "key" to row.key.external(), "scheduleId" to row.key.scheduleId, "revision" to row.key.revision,
            "nominalLocal" to row.key.nominal, "fold" to row.key.fold, "anchorUtc" to utc(row.anchor),
            "dueUtc" to row.due?.let(::utc), "offsetMinutes" to row.offsetMinutes, "decision" to row.decision,
            "window" to row.window, "asOf" to utc(row.asOf), "actionSha256" to row.actionSha256,
            "state" to row.state, "attempts" to row.attempts, "retryAt" to row.retryAt?.let(::utc),
            "failure" to row.failure, "sources" to records(row.sources.map { com.google.gson.JsonPrimitive(it.name) }),
        )
    }

    fun cursor(cursor: SortKey?): JsonObject? {
        return cursor?.let { record("anchorUtc" to utc(it.anchor), "key" to it.occurrence.external()) }
    }

    fun window(window: PlanWindow): JsonObject {
        return record(
            "id" to window.id, "from" to utc(window.from), "until" to utc(window.until),
            "asOf" to utc(window.asOf), "cutoff" to window.cutoff, "cursor" to cursor(window.cursor),
            "rows" to window.rows, "complete" to window.complete,
        )
    }
}
