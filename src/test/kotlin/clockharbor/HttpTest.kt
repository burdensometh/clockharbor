package clockharbor

import clockharbor.journal.*
import clockharbor.service.ClockHarborServer
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class HttpTest {
    @TempDir lateinit var directory: Path

    @Test
    fun manualHttpFlowExposesDurableGateAndCursor() {
        val runtime = dueWork(directory.resolve("http"))
        ClockHarborServer(runtime, 0).use { service ->
            service.start()
            HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build().use { client ->
                fun request(path: String, body: String? = null, control: Boolean = true): HttpResponse<String> {
                    val request = HttpRequest.newBuilder(URI.create(service.url + path))
                    if (body != null) {
                        request.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body))
                    }
                    if (control) {
                        request.header("X-ClockHarbor-Control", "1")
                    }
                    return client.send(request.build(), HttpResponse.BodyHandlers.ofString())
                }
                assertEquals(200, request("/health").statusCode())
                assertEquals(403, request("/v1/drain", """{"requestId":"a","waitMillis":0}""", false).statusCode())
                assertEquals(400, request("/v1/receipts?after=1&after=2").statusCode())
                val closure = request("/v1/drain", """{"requestId":"a","waitMillis":0}""")
                assertEquals(200, closure.statusCode())
                assertTrue(V1Json.objectText(closure.body()).obj("state").bool("closed"))
                assertEquals(409, request("/v1/resume", """{"expectedEpoch":0}""").statusCode())
                assertEquals(200, request("/v1/resume", """{"expectedEpoch":1}""").statusCode())
                val eligible = request("/v1/occurrences?limit=1")
                val item = V1Json.objectText(eligible.body()).array("rows").single().asJsonObject
                assertEquals("READY", item.string("state"))
                assertEquals("2024-03-10T06:55:00Z", item.string("dueUtc"))
            }
        }
    }

    @Test
    fun planDrainEndpointsIsolateOneScheduleAndSurviveStatusView() {
        val runtime = dueWork(directory.resolve("plan-http"), listOf("blocked", "open"))
        ClockHarborServer(runtime, 0).use { service ->
            service.start()
            HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build().use { client ->
                fun request(path: String, body: String? = null, control: Boolean = true): HttpResponse<String> {
                    val http = HttpRequest.newBuilder(URI.create(service.url + path))
                    if (body != null) {
                        http.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body))
                    }
                    if (control) {
                        http.header("X-ClockHarbor-Control", "1")
                    }
                    return client.send(http.build(), HttpResponse.BodyHandlers.ofString())
                }
                assertEquals(403, request("/v1/plans/drain", """{"schedule":"blocked","requestId":"a","waitMillis":0}""", false).statusCode())
                val closure = request("/v1/plans/drain", """{"schedule":"blocked","requestId":"a","waitMillis":0}""")
                assertEquals(200, closure.statusCode())
                val body = V1Json.objectText(closure.body())
                assertEquals("blocked", body.obj("state").string("schedule"))
                assertTrue(body.obj("state").bool("closed"))
                assertEquals(1L, body.integer("requestedEpoch"))
                assertEquals(409, request("/v1/plans/drain", """{"schedule":"unknown","requestId":"b","waitMillis":0}""").statusCode())
                assertEquals(409, request("/v1/plans/resume", """{"schedule":"blocked","expectedEpoch":0}""").statusCode())

                val status = V1Json.objectText(request("/v1/status").body())
                val planGate = status.array("planDrains").single().asJsonObject
                assertEquals("blocked", planGate.string("schedule"))
                assertTrue(planGate.bool("closed"))

                val dispatch = V1Json.objectText(request("/v1/dispatch?schedule=blocked").body())
                assertEquals(1L, dispatch.obj("dispatch").integer("readyButPlanDrainClosed"))
                assertEquals("blocked", dispatch.obj("planDrain").string("schedule"))

                assertEquals(200, request("/v1/plans/resume", """{"schedule":"blocked","expectedEpoch":1}""").statusCode())
                val reopened = V1Json.objectText(request("/v1/dispatch?schedule=blocked").body())
                assertEquals(0L, reopened.obj("dispatch").integer("readyButPlanDrainClosed"))
                assertNull(reopened.get("planDrain").takeUnless { it.isJsonNull })
            }
        }
    }
}
