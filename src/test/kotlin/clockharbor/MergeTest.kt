package clockharbor

import clockharbor.calendar.BacklogMerge
import clockharbor.calendar.GapPolicy
import clockharbor.journal.EventFilter
import clockharbor.journal.JournalEventKind
import clockharbor.journal.V1Codec
import clockharbor.journal.activeWindow
import clockharbor.journal.audit
import clockharbor.journal.eventPage
import clockharbor.journal.int
import clockharbor.journal.integer
import clockharbor.journal.occurrences
import clockharbor.journal.stateCounts
import clockharbor.planner.OccurrenceState
import clockharbor.service.RuntimeState
import clockharbor.zones.ZoneSnapshot
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class MergeTest {
    @TempDir lateinit var directory: Path

    private val sweepNow = stamp("2024-03-10T07:05:30Z")

    private fun utcZone(state: RuntimeState): ZoneSnapshot {
        val zone = ZoneSnapshot(
            "Fixture/UTC", "merge", stamp("2024-01-01T00:00:00Z"), stamp("2025-01-01T00:00:00Z"), 0, emptyList(),
        )
        state.zones.register(zone)
        return zone
    }

    private fun mergedHome(name: String): RuntimeState {
        val state = initialized(directory.resolve(name))
        publish(state, "coalesce", "* * 10 3 *", zone = utcZone(state), merge = BacklogMerge.LATEST)
        state.advance(sweepNow)
        return state
    }

    private fun rows(state: RuntimeState) = state.journal.read { it.occurrences(null, 40) }

    @Test
    fun backlogCoalescesToLatestAndRecordsRepresentative() {
        val state = mergedHome("merge")
        assertTrue(state.sweep.step(state.now(), 512, 1).window?.complete == true)
        val rows = rows(state)
        assertEquals(11, rows.size)
        val representative = rows.single { it.key.nominal == "2024-03-10T07:04" }
        val onTime = rows.single { it.key.nominal == "2024-03-10T07:05" }
        assertEquals(OccurrenceState.READY, representative.state)
        assertEquals(OccurrenceState.READY, onTime.state)
        assertNull(representative.supersededBy)
        assertNull(onTime.supersededBy)
        val superseded = rows.filter { it.state == OccurrenceState.SUPERSEDED }
        assertEquals(9, superseded.size)
        assertEquals("coalesce/1/2024-03-10T07:04/0", representative.key.external())
        assertTrue(superseded.all { it.supersededBy == representative.key })
        assertEquals(0, rows.count { it.state == OccurrenceState.HELD })

        val merges = state.journal.read { it.eventPage(EventFilter(kind = JournalEventKind.BACKLOG_MERGED)) }
        assertEquals(1, merges.items.size)
        val event = merges.items.single()
        assertEquals("coalesce", event.schedule)
        assertEquals(representative.key, event.key)
        assertEquals(9, event.details.int("superseded"))
        assertEquals(representative.anchor, event.details.integer("representativeAnchor"))

        // The representative and the exactly-due ordinary trigger both execute on their own.
        assertEquals(representative.key, state.claims.acquire("worker", 5000)?.claim?.key)
        assertEquals(onTime.key, state.claims.acquire("worker", 5000)?.claim?.key)
        assertNull(state.claims.acquire("worker", 5000))
        state.journal.audit(state.effects)
    }

    @Test
    fun heldCandidatesStayInvisibleToWorkersUntilWindowCompletes() {
        val state = mergedHome("partial")
        val first = state.sweep.step(state.now(), 4, 1)
        assertEquals(4, first.appended)
        assertTrue(first.pendingWindow)
        assertEquals(4L, state.journal.read { it.stateCounts()[OccurrenceState.HELD] ?: 0 })
        assertNull(state.claims.acquire("worker", 5000))
        val second = state.sweep.step(state.now(), 4, 1)
        assertTrue(second.pendingWindow)
        assertNull(state.claims.acquire("worker", 5000))
        assertEquals(0, rows(state).count { it.state != OccurrenceState.HELD })

        val third = state.sweep.step(state.now(), 4, 1)
        assertFalse(third.pendingWindow)
        assertEquals(9, rows(state).count { it.state == OccurrenceState.SUPERSEDED })
        val work = state.claims.acquire("worker", 5000)
        assertEquals("coalesce/1/2024-03-10T07:04/0", work?.claim?.key?.external())
        state.journal.audit(state.effects)
    }

    @Test
    fun interruptedSweepReleasesSameRepresentativeAfterReopen() {
        val state = mergedHome("reopen")
        val interrupted = RuntimeState.open(state.home, afterPage = {
            if (it.rows >= 8L) error("halt after partial merge window")
        })
        assertThrows(IllegalStateException::class.java) { interrupted.sweep.step(sweepNow, 4, 4) }
        assertEquals(8L, state.journal.read { it.activeWindow()?.rows })

        val resumed = RuntimeState.open(state.home)
        assertNull(resumed.claims.acquire("worker", 5000))
        assertTrue(resumed.sweep.step(resumed.now(), 4, 4).window?.complete == true)
        val rows = rows(resumed)
        assertEquals(11, rows.size)
        val representative = rows.single { it.state == OccurrenceState.READY && it.key.nominal == "2024-03-10T07:04" }
        assertEquals("coalesce/1/2024-03-10T07:04/0", representative.key.external())
        assertEquals(9, rows.count { it.state == OccurrenceState.SUPERSEDED && it.supersededBy == representative.key })
        assertEquals(0, rows.count { it.state == OccurrenceState.HELD })
        resumed.journal.audit(resumed.effects)
    }

    @Test
    fun sameInstantBacklogIsDecidedByOriginalOccurrenceOrder() {
        val state = initialized(directory.resolve("tie"))
        publish(state, "tie", "30 2,3 10 3 *", gap = GapPolicy.SHIFT_BY_GAP, merge = BacklogMerge.LATEST)
        val now = stamp("2024-03-10T07:31:30Z")
        state.advance(now)
        assertTrue(state.sweep.step(now, 16, 2).window?.complete == true)
        val rows = rows(state)
        assertEquals(2, rows.size)
        assertEquals(rows[0].anchor, rows[1].anchor)
        val representative = rows.single { it.state == OccurrenceState.READY }
        assertEquals("2024-03-10T03:30", representative.key.nominal)
        val replaced = rows.single { it.state == OccurrenceState.SUPERSEDED }
        assertEquals("2024-03-10T02:30", replaced.key.nominal)
        assertEquals(representative.key, replaced.supersededBy)
        state.journal.audit(state.effects)
    }

    @Test
    fun latenessSkipsStayTerminalAndSingletonBacklogMergesQuietly() {
        val state = initialized(directory.resolve("late"))
        publish(state, "sparse", "* * 10 3 *", age = 120_000, zone = utcZone(state), merge = BacklogMerge.LATEST)
        state.advance(sweepNow)
        assertTrue(state.sweep.step(state.now(), 512, 1).window?.complete == true)
        val rows = rows(state)
        assertEquals(9, rows.count { it.state == OccurrenceState.SKIPPED_LATE })
        assertEquals(0, rows.count { it.state == OccurrenceState.SUPERSEDED })
        assertEquals(
            listOf("2024-03-10T07:04", "2024-03-10T07:05"),
            rows.filter { it.state == OccurrenceState.READY }.map { it.key.nominal },
        )
        val merges = state.journal.read { it.eventPage(EventFilter(kind = JournalEventKind.BACKLOG_MERGED)) }
        assertEquals(0, merges.items.size)
        state.journal.audit(state.effects)
    }

    @Test
    fun mergeGroupSpansRevisionsOfOneScheduleInOneWindow() {
        val state = initialized(directory.resolve("revisions"))
        val zone = utcZone(state)
        publish(state, "coalesce", "* * 10 3 *", zone = zone, merge = BacklogMerge.LATEST)
        publish(
            state, "coalesce", "* * 10 3 *", effective = stamp("2024-03-10T07:00:00Z"),
            zone = zone, expected = 1, merge = BacklogMerge.LATEST,
        )
        state.advance(sweepNow)
        assertTrue(state.sweep.step(state.now(), 512, 1).window?.complete == true)
        val rows = rows(state)
        assertEquals(11, rows.size)
        val representative = rows.single { it.state == OccurrenceState.READY && it.key.nominal == "2024-03-10T07:04" }
        assertEquals(2, representative.key.revision)
        assertEquals(9, rows.count { it.state == OccurrenceState.SUPERSEDED && it.supersededBy == representative.key })
        assertEquals(5, rows.count { it.state == OccurrenceState.SUPERSEDED && it.key.revision == 1 })
        state.journal.audit(state.effects)
    }

    @Test
    fun defaultPolicyKeepsEveryMissedTriggerIndependent() {
        val state = initialized(directory.resolve("plain"))
        publish(state, "plain", "* * 10 3 *", zone = utcZone(state))
        state.advance(sweepNow)
        assertTrue(state.sweep.step(state.now(), 512, 1).window?.complete == true)
        val rows = rows(state)
        assertEquals(11, rows.count { it.state == OccurrenceState.READY })
        assertEquals(0, rows.count { it.state == OccurrenceState.HELD || it.state == OccurrenceState.SUPERSEDED })
        assertEquals("plain/1/2024-03-10T06:55/0", state.claims.acquire("worker", 5000)?.claim?.key?.external())
        state.journal.audit(state.effects)
    }

    @Test
    fun eachWindowMergesOnlyItsOwnBacklog() {
        val state = mergedHome("windows")
        assertTrue(state.sweep.step(state.now(), 512, 1).window?.complete == true)
        val later = sweepNow + 3 * 60_000
        state.advance(later)
        assertTrue(state.sweep.step(later, 512, 1).window?.complete == true)
        val rows = rows(state)
        assertEquals(14, rows.size)
        assertEquals(
            listOf("2024-03-10T07:04", "2024-03-10T07:05", "2024-03-10T07:07", "2024-03-10T07:08"),
            rows.filter { it.state == OccurrenceState.READY }.map { it.key.nominal },
        )
        val second = rows.single { it.key.nominal == "2024-03-10T07:07" }
        assertEquals(
            listOf("2024-03-10T07:06"),
            rows.filter { it.supersededBy == second.key }.map { it.key.nominal },
        )
        assertEquals(10, rows.count { it.state == OccurrenceState.SUPERSEDED })
        val merges = state.journal.read { it.eventPage(EventFilter(kind = JournalEventKind.BACKLOG_MERGED)) }
        assertEquals(listOf(9, 1), merges.items.map { it.details.int("superseded") })
        state.journal.audit(state.effects)
    }

    @Test
    fun heldWindowSurvivesExportRestoreBeforeCompletion() {
        val state = mergedHome("midwindow")
        val first = state.sweep.step(state.now(), 4, 1)
        assertTrue(first.pendingWindow)
        val codec = V1Codec()
        val archive = directory.resolve("midwindow-v1.jsonl")
        codec.export(state.journal, state.effects, archive)
        val restored = directory.resolve("restored-mid")
        codec.restore(archive, restored)
        val reopened = RuntimeState.open(restored)
        assertEquals(4L, reopened.journal.read { it.stateCounts()[OccurrenceState.HELD] ?: 0 })
        assertNull(reopened.claims.acquire("worker", 5000))
        assertTrue(reopened.sweep.step(reopened.now(), 4, 8).window?.complete == true)
        val rows = rows(reopened)
        val representative = rows.single { it.state == OccurrenceState.READY && it.key.nominal == "2024-03-10T07:04" }
        assertEquals("coalesce/1/2024-03-10T07:04/0", representative.key.external())
        assertEquals(9, rows.count { it.state == OccurrenceState.SUPERSEDED && it.supersededBy == representative.key })
        reopened.journal.audit(reopened.effects)
    }

    @Test
    fun mergeSurvivesExportRestoreAndAudit() {        val state = mergedHome("portable")
        assertTrue(state.sweep.step(state.now(), 512, 1).window?.complete == true)
        val codec = V1Codec()
        val archive = directory.resolve("merge-v1.jsonl")
        val report = codec.export(state.journal, state.effects, archive)
        val restored = directory.resolve("restored")
        assertEquals(report, codec.restore(archive, restored))
        val reopened = RuntimeState.open(restored)
        val rows = rows(reopened)
        val representative = rows.single { it.key.nominal == "2024-03-10T07:04" }
        assertEquals(9, rows.count { it.state == OccurrenceState.SUPERSEDED && it.supersededBy == representative.key })
        reopened.journal.audit(reopened.effects)
        val copy = directory.resolve("merge-copy.jsonl")
        assertEquals(report, codec.export(reopened.journal, reopened.effects, copy))
        assertArrayEquals(Files.readAllBytes(archive), Files.readAllBytes(copy))
        assertEquals(representative.key, reopened.claims.acquire("worker", 5000)?.claim?.key)
    }

    @Test
    fun baselineChronicleWithoutMergeColumnRestores() {
        val fixture = Path.of("fixtures/chronicle-v1.jsonl")
        assertTrue(Files.isRegularFile(fixture), "committed baseline chronicle is missing")
        val restored = directory.resolve("baseline")
        val report = V1Codec().restore(fixture, restored)
        assertEquals(48, report.rows)
        val state = RuntimeState.open(restored)
        state.journal.audit(state.effects)
        val rows = state.journal.read { it.occurrences(null, 40) }
        assertEquals(9, rows.size)
        assertTrue(rows.all { it.supersededBy == null })
        assertEquals(0, rows.count { it.state == OccurrenceState.HELD || it.state == OccurrenceState.SUPERSEDED })
    }
}
