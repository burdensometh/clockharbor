package clockharbor.service

import clockharbor.journal.V1Json
import clockharbor.journal.record
import clockharbor.journal.records
import clockharbor.planner.NominalDecision
import clockharbor.planner.NominalTrace
import clockharbor.planner.RevisionTrace
import com.google.gson.JsonObject

internal fun trace(runtime: RuntimeState, input: RequestInput): JsonObject {
    input.query("schedule", "nominal", "publication")
    return nominalTrace(runtime.trace.explain(input.value("schedule"), input.value("nominal"), input.number("publication")))
}

internal fun nominalTrace(trace: NominalTrace): JsonObject = record(
    "schedule" to trace.schedule, "nominalLocal" to trace.label, "publication" to trace.publication,
    "revisions" to records(trace.choices.map(::revisionTrace)),
)

private fun revisionTrace(trace: RevisionTrace): JsonObject = record(
    "revision" to trace.revision.number, "effectiveAt" to V1Json.utc(trace.revision.effectiveAt),
    "until" to trace.until?.let(V1Json::utc), "cron" to trace.revision.draft.cron.expression,
    "zoneId" to trace.revision.draft.zoneId, "zoneVersion" to trace.revision.draft.zoneVersion,
    "zoneSha256" to trace.revision.draft.zoneSha256, "choices" to records(trace.candidates.map(::nominalDecision)),
)

private fun nominalDecision(decision: NominalDecision): JsonObject {
    val resolution = decision.resolution
    return record(
        "key" to decision.occurrence?.external(), "notice" to decision.notice, "fold" to resolution?.ordinal,
        "anchorUtc" to resolution?.anchor?.let(V1Json::utc), "dueUtc" to resolution?.due?.let(V1Json::utc),
        "offsetMinutes" to resolution?.offsetMinutes, "resolution" to resolution?.policy,
        "sources" to records(decision.sources.map { com.google.gson.JsonPrimitive(it.name) }),
    )
}
