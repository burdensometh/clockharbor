package clockharbor.service

import clockharbor.calendar.CivilTime
import clockharbor.calendar.checkedId
import clockharbor.journal.*
import clockharbor.planner.OccurrenceKey
import com.google.gson.JsonObject
import com.sun.net.httpserver.HttpExchange

internal class HttpRoutes(private val state: RuntimeState, private val pageSize: Int, private val tickPages: Int) {
    fun handle(exchange: HttpExchange): JsonObject {
        val input = RequestInput(exchange)
        val route = exchange.requestMethod + " " + exchange.requestURI.rawPath
        return when (route) {
            "GET /health" -> {
                input.query()
                record("service" to "clockharbor", "format" to 1)
            }
            "GET /v1/status" -> {
                input.query()
                state.observations.status()
            }
            "GET /v1/dispatch" -> {
                input.query("schedule")
                state.operations.dispatch(input.id("schedule"))
            }
            "GET /v1/zones" -> {
                input.query()
                record("zones" to records(state.zones.bindings().map {
                    record("zoneId" to it.key.zoneId, "version" to it.key.version, "sha256" to it.sha256)
                }))
            }
            "POST /v1/zones" -> register(input)
            "GET /v1/schedules" -> {
                input.query("schedule")
                state.observations.schedules(input.id("schedule"))
            }
            "POST /v1/schedules" -> publish(input)
            "POST /v1/seed" -> seed(input)
            "GET /v1/preview" -> preview(input)
            "GET /v1/trace" -> trace(state, input)
            "GET /v1/windows" -> {
                input.query("limit")
                state.observations.windows(input.size("limit", 100, 1000))
            }
            "GET /v1/window" -> {
                input.query("id")
                state.operations.window(requireNotNull(input.number("id")) { "missing window ID" })
            }
            "GET /v1/occurrences" -> {
                input.query("afterKey", "afterAnchor", "limit", "schedule")
                state.observations.occurrencePage(input.cursor(), input.size("limit", 100, 1000), input.id("schedule"))
            }
            "GET /v1/occurrence" -> {
                input.query("key")
                state.observations.occurrence(OccurrenceKey.parse(input.value("key")))
            }
            "GET /v1/receipts" -> {
                input.query("after", "through", "limit")
                state.observations.receiptPage(input.number("after") ?: 0, input.number("through"), input.size("limit", 100, 1000))
            }
            "GET /v1/timeline" -> state.observations.timeline(input)
            "GET /v1/events" -> events(state, input)
            "POST /v1/advance" -> advance(input)
            "POST /v1/tick" -> tick(input)
            "POST /v1/reconcile" -> reconcile(input)
            "POST /v1/drain" -> drain(input)
            "POST /v1/resume" -> resume(input)
            "POST /v1/plans/drain" -> planDrain(input)
            "POST /v1/plans/resume" -> planResume(input)
            else -> throw HttpProblem(404, "unknown ClockHarbor endpoint")
        }
    }

    private fun register(input: RequestInput): JsonObject {
        val snapshot = V1Json.readZone(input.query().mutation().body())
        state.zones.register(snapshot)
        return V1Json.zone(snapshot)
    }

    private fun publish(input: RequestInput): JsonObject {
        val draft = V1Json.readDraft(input.query().mutation().body())
        val revision = state.publish.submit(draft, state.now())
        return V1Json.revision(revision)
    }

    private fun seed(input: RequestInput): JsonObject {
        val request = SeedView.decode(input.query().mutation().body())
        return SeedView.report(state.seed.install(request.pack, request.expected, state.now()))
    }

    private fun preview(input: RequestInput): JsonObject {
        input.query("schedule", "from", "until", "limit", "afterKey", "afterAnchor", "publication")
        val schedule = checkedId(input.value("schedule"), "schedule")
        val from = CivilTime.minute(input.value("from"))
        val until = CivilTime.minute(input.value("until"))
        val cursor = input.cursor()
        val publication = input.number("publication")
        require(cursor == null || publication != null) { "preview continuation requires its publication" }
        val page = state.preview.run(schedule, from, until, input.size("limit", 100, 1000), cursor, publication)
        return previewPage(page)
    }

    private fun advance(input: RequestInput): JsonObject {
        val obj = input.query().mutation().body().fields(setOf("asOf"))
        val now = state.advance(CivilTime.instant(obj.string("asOf")).toEpochMilli())
        return record("logicalUtc" to V1Json.utc(now))
    }

    private fun tick(input: RequestInput): JsonObject {
        input.query("pageSize", "pages").mutation()
        val size = input.size("pageSize", pageSize, 512)
        val pages = input.size("pages", tickPages, 128)
        return sweepProgress(state.sweep.step(state.now(), size, pages))
    }

    private fun reconcile(input: RequestInput): JsonObject {
        input.query("after", "limit").mutation()
        val page = state.claims.reconcile(input.optional("after"), input.size("limit", 100, 1000))
        return recoveryPage(page)
    }

    private fun drain(input: RequestInput): JsonObject {
        val obj = input.query().mutation().body().fields(setOf("requestId", "waitMillis"), setOf("maxKeys"))
        val keys = if (obj.has("maxKeys")) obj.int("maxKeys") else 100
        return drainReport(state.drain.close(obj.string("requestId"), obj.integer("waitMillis"), keys))
    }

    private fun resume(input: RequestInput): JsonObject {
        val obj = input.query().mutation().body().fields(setOf("expectedEpoch"))
        return drainState(state.drain.resume(obj.integer("expectedEpoch")))
    }

    private fun planDrain(input: RequestInput): JsonObject {
        val obj = input.query().mutation().body().fields(setOf("schedule", "requestId", "waitMillis"), setOf("maxKeys"))
        val schedule = checkedId(obj.string("schedule"), "schedule")
        val keys = if (obj.has("maxKeys")) obj.int("maxKeys") else 100
        return planDrainReport(state.planDrain.close(schedule, obj.string("requestId"), obj.integer("waitMillis"), keys))
    }

    private fun planResume(input: RequestInput): JsonObject {
        val obj = input.query().mutation().body().fields(setOf("schedule", "expectedEpoch"))
        return planDrainState(state.planDrain.resume(checkedId(obj.string("schedule"), "schedule"), obj.integer("expectedEpoch")))
    }
}
