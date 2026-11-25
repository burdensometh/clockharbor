package clockharbor.service

import clockharbor.journal.EventFilter
import clockharbor.journal.EventPage
import clockharbor.journal.JournalEvent
import clockharbor.journal.JournalEventKind
import clockharbor.journal.V1Json
import clockharbor.journal.eventPage
import clockharbor.journal.record
import clockharbor.journal.records
import com.google.gson.JsonObject

internal fun events(runtime: RuntimeState, input: RequestInput): JsonObject {
    input.query("after", "through", "limit", "kind", "schedule")
    val filter = EventFilter(
        input.number("after") ?: 0,
        input.number("through"),
        input.size("limit", 100, 1000),
        input.optional("kind")?.let(JournalEventKind::valueOf),
        input.id("schedule"),
    )
    return eventView(runtime.journal.read { it.eventPage(filter) })
}

internal fun eventView(page: EventPage): JsonObject = record(
    "events" to records(page.items.map(::eventView)), "next" to page.next,
    "through" to page.through, "more" to page.more,
)

private fun eventView(event: JournalEvent): JsonObject = record(
    "sequence" to event.sequence, "logicalUtc" to V1Json.utc(event.logicalAt),
    "kind" to event.kind, "schedule" to event.schedule, "key" to event.key?.external(),
    "details" to event.details,
)
