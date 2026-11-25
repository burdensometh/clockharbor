package clockharbor

import clockharbor.calendar.GapPolicy
import clockharbor.journal.*
import clockharbor.planner.OccurrenceState
import clockharbor.service.RuntimeState
import clockharbor.zones.ZoneSnapshot
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class PlannerTest {
    @TempDir lateinit var directory: Path

    @Test
    fun durableTieCursorRetainsEveryLabelAndFrozenLateness() {
        val home = directory.resolve("active")
        val seed = initialized(home)
        publish(seed, "shift", "30 2,3 10 3 *", gap = GapPolicy.SHIFT_BY_GAP)
        publish(seed, "late", "28-30 3 10 3 *", age = 120_000)
        val first = stamp("2024-03-10T07:30:00Z")
        seed.advance(first)
        val interrupted = RuntimeState.open(home, afterPage = {
            if (it.rows == 3L) error("after durable page")
        })
        assertThrows(IllegalStateException::class.java) {
            interrupted.sweep.step(first, 1, 4)
        }
        val intermediate = seed.journal.read { it.activeWindow() }!!
        assertEquals(first, intermediate.cursor?.anchor)
        assertEquals(3L, intermediate.rows)

        val restored = RuntimeState.open(home)
        val later = first + 600_000
        restored.advance(later)
        val recovered = restored.sweep.step(later, 1, 10)
        assertEquals(first, recovered.window?.asOf)
        val rows = restored.journal.read { it.occurrences(null, 20) }
        assertEquals(5, rows.size)
        assertEquals(5, rows.count { it.state == OccurrenceState.READY })
        assertEquals(listOf("2024-03-10T02:30", "2024-03-10T03:30"), rows.filter { it.key.scheduleId == "shift" }.map { it.key.nominal })
        assertEquals(march, intermediate.from)
        assertEquals(first + 60_000, recovered.coveredUntil)
    }

    @Test
    fun revisionActivationUsesResolvedUtcAndRetainsContentVersion() {
        val state = initialized(directory.resolve("versions"))
        val original = west()
        val new = ZoneSnapshot(original.zoneId, "fixtureB", original.from, original.until, -270, emptyList())
        state.zones.register(new)
        publish(state, "rules", "30 1 3 11 *", zone = original)
        publish(state, "rules", "30 1 3 11 *", effective = stamp("2024-11-03T06:00:00Z"), expected = 1, zone = new)
        val from = stamp("2024-11-03T05:00:00Z")
        val until = stamp("2024-11-03T07:00:00Z")
        val one = state.preview.run("rules", from, until, 1, null)
        assertTrue(one.more)
        val two = state.preview.run("rules", from, until, 1, one.cursor)
        assertFalse(two.more)
        assertEquals(1, one.rows.single().key.revision)
        assertEquals(2, two.rows.single().key.revision)
        assertEquals(stamp("2024-11-03T05:30:00Z"), one.rows.single().due)
        assertEquals(stamp("2024-11-03T06:00:00Z"), two.rows.single().due)
        assertThrows(IllegalArgumentException::class.java) {
            state.zones.register(ZoneSnapshot(original.zoneId, original.version, original.from, original.until, -270, emptyList()))
        }
    }

    @Test
    fun missingZoneCoverageLeavesLastCommittedBoundaryUntouched() {
        val state = initialized(directory.resolve("coverage"))
        val until = march + 60_000
        val tiny = ZoneSnapshot("Fixture/Short", "a", march, until, 0, emptyList())
        state.zones.register(tiny)
        publish(state, "short", "* * * * *", zone = tiny)
        assertEquals(until, state.sweep.step(march, 16, 1).coveredUntil)
        state.advance(until)
        assertThrows(IllegalArgumentException::class.java) { state.sweep.step(until, 16, 1) }
        val reopened = RuntimeState.open(state.home)
        assertEquals(until, reopened.journal.read { it.coveredUntil() })
        assertEquals(1, reopened.journal.read { it.occurrences(null, 10) }.size)
        assertEquals(0L, reopened.journal.read { it.activeWindow()?.rows })
    }
}
