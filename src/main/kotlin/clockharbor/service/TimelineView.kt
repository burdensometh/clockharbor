package clockharbor.service

import clockharbor.calendar.CivilTime
import clockharbor.journal.FirePosition
import clockharbor.journal.TimelineQuery
import clockharbor.journal.V1Json
import clockharbor.journal.record
import com.google.gson.JsonObject

internal fun timelineCursor(firedAt: String?, observed: Long?): FirePosition? {
    require((firedAt == null) == (observed == null)) { "cursor requires both its firedAt and sequence" }
    return firedAt?.let { FirePosition(CivilTime.instant(it).toEpochMilli(), requireNotNull(observed)) }
}

internal fun Observations.timeline(input: RequestInput): JsonObject {
    input.query("from", "until", "schedule", "limit", "through", "afterAt", "afterSeq")
    return timeline(
        TimelineQuery(
            CivilTime.instant(input.value("from")).toEpochMilli(),
            CivilTime.instant(input.value("until")).toEpochMilli(),
            input.id("schedule"), input.size("limit", 100, 1000),
            input.number("through"), timelineCursor(input.optional("afterAt"), input.number("afterSeq")),
        ),
    )
}

internal fun firePosition(value: FirePosition?): JsonObject? {
    return value?.let { record("firedAtUtc" to V1Json.utc(it.firedAt), "sequence" to it.observed) }
}
