package clockharbor

import clockharbor.calendar.ActionSpec
import clockharbor.calendar.CivilTime
import clockharbor.calendar.Cron
import clockharbor.calendar.FoldPolicy
import clockharbor.calendar.GapPolicy
import clockharbor.calendar.Lateness
import clockharbor.calendar.LatenessMode
import clockharbor.calendar.OccurrenceSource
import clockharbor.calendar.RetryPolicy
import clockharbor.calendar.RevisionDraft
import clockharbor.journal.*
import clockharbor.planner.OccurrenceState
import clockharbor.service.RuntimeState
import clockharbor.zones.ZoneSnapshot
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class ExplicitMinutesTest {
    @TempDir lateinit var directory: Path

    private fun sourcesAt(state: RuntimeState, nominal: String): List<Set<OccurrenceSource>> {
        return state.journal.read { tx ->
            tx.occurrences(null, 500).filter { it.key.nominal == nominal }.map { it.sources }
        }
    }

    @Test
    fun explicitMinuteThatMatchesCronIsOneRowShowingBothSources() {
        val state = initialized(directory.resolve("merge"))
        // Cron already owns 03:15 local; naming the same minute explicitly must not duplicate it.
        publish(state, "merged", "15 3 10 3 *", explicit = listOf("2024-03-10T03:15"))
        state.advance(stamp("2024-03-10T07:30:00Z"))
        state.sweep.step(stamp("2024-03-10T07:30:00Z"), 64, 8)

        assertEquals(listOf(setOf(OccurrenceSource.CRON, OccurrenceSource.EXPLICIT)), sourcesAt(state, "2024-03-10T03:15"))
        val rows = state.journal.read { it.occurrences(null, 500) }.filter { it.key.nominal == "2024-03-10T03:15" }
        assertEquals(1, rows.size)
        assertEquals(stamp("2024-03-10T07:15:00Z"), rows.single().due)
    }

    @Test
    fun explicitMinuteThatMissesCronStillTriggers() {
        val state = initialized(directory.resolve("outside"))
        publish(state, "odd", "30 2 10 3 *", explicit = listOf("2024-03-10T04:07"))
        state.advance(stamp("2024-03-10T08:30:00Z"))
        state.sweep.step(stamp("2024-03-10T08:30:00Z"), 64, 8)
        val rows = state.journal.read { it.occurrences(null, 500) }.sortedBy { it.anchor }
        assertEquals(listOf("2024-03-10T02:30", "2024-03-10T04:07"), rows.map { it.key.nominal })
        // 02:30 sits in the spring-forward gap and is skipped; only the explicit minute survives.
        assertEquals(OccurrenceState.SKIPPED_GAP, rows[0].state)
        assertEquals(OccurrenceState.READY, rows[1].state)
        assertEquals(setOf(OccurrenceSource.EXPLICIT), rows[1].sources)
    }

    @Test
    fun foldedExplicitMinuteKeepsSeparateKeysSharingBothSources() {
        val state = initialized(directory.resolve("fold"))
        publish(state, "folded", "30 1 3 11 *", explicit = listOf("2024-11-03T01:30"))
        val from = stamp("2024-11-03T05:00:00Z")
        val until = stamp("2024-11-03T07:00:00Z")
        val preview = state.preview.run("folded", from, until, 10, null)
        assertEquals(listOf(0, 1), preview.rows.map { it.key.fold })
        assertEquals(2, preview.rows.size)
        assertTrue(preview.rows.all { it.sources == setOf(OccurrenceSource.CRON, OccurrenceSource.EXPLICIT) })
        assertEquals(
            listOf(stamp("2024-11-03T05:30:00Z"), stamp("2024-11-03T06:30:00Z")),
            preview.rows.map { it.due },
        )
    }

    @Test
    fun revisionSwitchMidFoldAssignsEachFoldByResolvedUtc() {
        val state = initialized(directory.resolve("switch"))
        val westB = ZoneSnapshot("Fixture/West", "fixtureB", west().from, west().until, -270, emptyList())
        state.zones.register(westB)
        publish(state, "midfold", "30 1 3 11 *", explicit = listOf("2024-11-03T01:30"))
        // The successor activates between the two folds of 01:30 local.
        publish(
            state, "midfold", "30 1 3 11 *", effective = stamp("2024-11-03T06:00:00Z"),
            explicit = listOf("2024-11-03T01:30"), zone = westB, expected = 1,
        )
        val from = stamp("2024-11-03T05:00:00Z")
        val until = stamp("2024-11-03T07:00:00Z")
        val rows = state.preview.run("midfold", from, until, 10, null).rows
        // First fold resolves to 05:30Z under revision 1; the second resolves to 06:00Z under the revised offset.
        assertEquals(listOf(1, 2), rows.map { it.key.revision })
        assertEquals(listOf(stamp("2024-11-03T05:30:00Z"), stamp("2024-11-03T06:00:00Z")), rows.map { it.due })
        assertTrue(rows.all { it.sources == setOf(OccurrenceSource.CRON, OccurrenceSource.EXPLICIT) })

        val trace = state.trace.explain("midfold", "2024-11-03T01:30", null)
        val both = setOf(OccurrenceSource.CRON, OccurrenceSource.EXPLICIT)
        assertTrue(trace.choices.flatMap { it.candidates }.all { it.sources == both })
        assertEquals(listOf(1, 2), trace.choices.map { it.revision.number })
    }

    @Test
    fun sourcesSurviveArchiveRoundTripAndAudit() {
        val state = initialized(directory.resolve("archive"))
        publish(state, "keep", "15 3 10 3 *", explicit = listOf("2024-03-10T03:15"))
        state.advance(stamp("2024-03-10T07:30:00Z"))
        state.sweep.step(stamp("2024-03-10T07:30:00Z"), 64, 8)
        state.journal.audit(state.effects)

        val codec = V1Codec()
        val before = directory.resolve("before.jsonl")
        val after = directory.resolve("after.jsonl")
        val report = codec.export(state.journal, state.effects, before)
        val restoredPath = directory.resolve("restored")
        assertEquals(report, codec.restore(before, restoredPath))
        val reopened = RuntimeState.open(restoredPath)
        assertEquals(listOf(setOf(OccurrenceSource.CRON, OccurrenceSource.EXPLICIT)), sourcesAt(reopened, "2024-03-10T03:15"))
        reopened.journal.audit(reopened.effects)
        codec.export(reopened.journal, reopened.effects, after)
        assertArrayEquals(before.toFile().readBytes(), after.toFile().readBytes())
    }

    @Test
    fun committedV1SampleStillRestoresWithDefaultCronSource() {
        val source = Path.of("fixtures", "chronicle-v1.jsonl").toAbsolutePath()
        val destination = directory.resolve("sample")
        V1Codec().restore(source, destination)
        val reopened = RuntimeState.open(destination)
        reopened.journal.audit(reopened.effects)
        val rows = reopened.journal.read { it.occurrences(null, 100) }
        assertTrue(rows.isNotEmpty())
        assertTrue(rows.all { it.sources == setOf(OccurrenceSource.CRON) })
    }

    @Test
    fun revisionDraftRejectsDuplicateOrMalformedExplicitMinutes() {
        val zone = west()
        fun draft(explicit: List<String>) = RevisionDraft(
            "bad", 0, march, Cron.compile("* * * * *"), zone.zoneId, zone.version, zone.sha256,
            GapPolicy.SKIP, FoldPolicy.EARLY, Lateness(LatenessMode.ALL),
            ActionSpec("record", "bad", "x"), RetryPolicy(1, 1000), explicit.map(CivilTime::label),
        )
        assertThrows(IllegalArgumentException::class.java) {
            draft(listOf("2024-03-10T03:15", "2024-03-10T03:15"))
        }
        assertThrows(RuntimeException::class.java) { draft(listOf("2024-03-10T03:15:30")) }
        assertThrows(IllegalArgumentException::class.java) {
            draft(List(65) { CivilTime.format(CivilTime.label("2024-03-10T03:00").plusMinutes(it.toLong())) })
        }
    }
}
