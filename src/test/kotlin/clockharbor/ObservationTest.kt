package clockharbor

import clockharbor.executor.ExecuteAction
import clockharbor.executor.ExecuteResult
import clockharbor.claims.WorkOutcome
import clockharbor.journal.*
import clockharbor.planner.ProjectionNotice
import clockharbor.service.RuntimeProfile
import clockharbor.zones.TzdbImport
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class ObservationTest {
    @TempDir lateinit var directory: Path

    @Test
    fun actualTimelineUsesItsOwnTimeAndSnapshotBoundary() {
        val state = dueWork(directory.resolve("timeline"), listOf("a", "b", "c"))
        val start = stamp("2024-03-10T07:00:00Z")
        val times = listOf(start + 1000, start, start)
        fun fire(now: Long) {
            val attempt = state.claims.acquire("worker", 5000)!!
            val expected = ExecuteAction(state.claims, state.effects, actualNow = { now })
                .run(attempt.claim.key, attempt.claim.token) as ExecuteResult.Committed
            state.claims.complete(attempt.claim.key, attempt.claim.token, WorkOutcome.Reported(expected.effect.receiptId))
        }

        fire(times[0])
        fire(times[1])
        val query = TimelineQuery(start, start + 2000, null, 1)
        val first = state.journal.read { it.fireTimeline(query) }
        assertEquals("b", first.rows.single().effect.key.scheduleId)
        assertEquals(2L, first.through)
        assertTrue(first.more)
        fire(times[2])
        val continued = state.journal.read { it.fireTimeline(query.copy(through = first.through, after = first.after)) }
        assertEquals("a", continued.rows.single().effect.key.scheduleId)
        assertFalse(continued.more)
        val all = state.journal.read { it.fireTimeline(query.copy(limit = 10)) }
        assertEquals(listOf("b", "c", "a"), all.rows.map { it.effect.key.scheduleId })
        assertEquals(3L, state.journal.audit(state.effects).effectRecords)
    }

    @Test
    fun traceExplainsFoldChoiceWithoutGeneratingWork() {
        val state = initialized(directory.resolve("trace"))
        publish(state, "fold", "30 1 3 11 *", fold = clockharbor.calendar.FoldPolicy.LATE)
        val trace = state.trace.explain("fold", "2024-11-03T01:30", null)
        assertEquals(
            listOf(ProjectionNotice.FOLD_FILTERED, ProjectionNotice.WOULD_FIRE),
            trace.choices.single().candidates.map { it.notice },
        )
        assertEquals(listOf(0, 1), trace.choices.single().candidates.map { it.occurrence?.fold })
        assertEquals(0, state.journal.read { it.occurrences(null, 4) }.size)
    }

    @Test
    fun profileAndInstalledTimeZoneArtifactRoundTrip() {
        val expected = RuntimeProfile(manual = true, initialAt = march, port = 0, pageSize = 1)
        val record = RuntimeProfile.decode(V1Json.objectText(expected.toRecord().toString()))
        assertEquals(expected, record)
        assertThrows(IllegalArgumentException::class.java) { record.checkMode(false) }
        val provider = TzdbImport()
        val selected = provider.versions("America/New_York").last()
        val result = provider.freeze(
            "America/New_York", selected.providerVersion,
            stamp("2024-01-01T00:00:00Z"), stamp("2025-01-01T00:00:00Z"),
        )
        assertEquals(selected.artifactVersion, result.version)
        assertEquals(listOf(-240, -300), result.transitions.map { it.offsetMinutes })
        assertEquals(result.sha256, V1Json.readZone(V1Json.zone(result)).sha256)
    }

    @Test
    fun storedLogicalClockFloorSurvivesLowerSample() {
        val state = initialized(directory.resolve("clock"))
        val floor = state.advance(march + 1000)
        val reopened = clockharbor.service.RuntimeState.open(state.home)
        assertEquals(floor, reopened.journal.write { it.sample(march - 5000) })
        assertEquals(floor, reopened.now())
    }
}
