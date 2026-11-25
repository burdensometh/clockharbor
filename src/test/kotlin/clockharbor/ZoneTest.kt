package clockharbor

import clockharbor.calendar.CivilTime
import clockharbor.calendar.FoldPolicy
import clockharbor.calendar.GapPolicy
import clockharbor.journal.V1Json
import clockharbor.zones.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

internal fun stamp(text: String): Long = CivilTime.instant(text).toEpochMilli()

internal fun west(version: String = "fixtureA"): ZoneSnapshot {
    return ZoneSnapshot(
        "Fixture/West", version, stamp("2024-01-01T00:00:00Z"), stamp("2025-01-01T00:00:00Z"), -300,
        listOf(
            Transition(stamp("2024-03-10T07:00:00Z"), -240),
            Transition(stamp("2024-11-03T06:00:00Z"), -300),
        ),
    )
}

class ZoneTest {
    @Test
    fun foldOrdinalsRemainStableAcrossPolicies() {
        val resolver = ZoneResolver(west())
        val label = CivilTime.label("2024-11-03T01:30")
        val both = resolver.resolve(label, GapPolicy.SKIP, FoldPolicy.BOTH)
        assertEquals(listOf(stamp("2024-11-03T05:30:00Z"), stamp("2024-11-03T06:30:00Z")), both.map { it.due })
        assertEquals(listOf(0, 1), both.map { it.ordinal })
        assertEquals(both.take(1), resolver.resolve(label, GapPolicy.SKIP, FoldPolicy.EARLY))
        assertEquals(both.takeLast(1), resolver.resolve(label, GapPolicy.SKIP, FoldPolicy.LATE))
    }

    @Test
    fun halfHourGapDoesNotAssumeDstIsAnHour() {
        val at = stamp("2024-10-05T15:30:00Z")
        val zone = ZoneSnapshot("Fixture/East", "half", west().from, west().until, 630, listOf(Transition(at, 660)))
        val resolver = ZoneResolver(zone)
        val label = CivilTime.label("2024-10-06T02:15")
        val skipped = resolver.resolve(label, GapPolicy.SKIP, FoldPolicy.EARLY).single()
        val shifted = resolver.resolve(label, GapPolicy.SHIFT_BY_GAP, FoldPolicy.EARLY).single()
        assertEquals(at, skipped.anchor)
        assertNull(skipped.due)
        assertEquals(Decision.GAP_SKIP, skipped.policy)
        assertEquals(at + 15 * 60_000, shifted.due)
        assertEquals("2024-10-06T02:45", CivilTime.format(resolver.actualLabel(shifted.due!!)))
    }

    @Test
    fun checkedZoneHashRoundTripAndRejectsSameLabelDrift() {
        val original = west()
        val encoded = V1Json.zone(original)
        assertEquals(original.sha256, V1Json.readZone(V1Json.objectText(encoded.toString())).sha256)
        encoded.addProperty("initialOffsetMinutes", -280)
        assertThrows(IllegalArgumentException::class.java) { V1Json.readZone(encoded) }
    }
}
