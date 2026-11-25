package clockharbor

import clockharbor.calendar.*
import clockharbor.journal.*
import clockharbor.planner.SeedPack
import clockharbor.service.RuntimeState
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class SeedAndEventsTest {
    @TempDir lateinit var directory: Path

    @Test
    fun invalidLastSeedRevisionRollsBackSnapshotAndEvents() {
        val state = RuntimeState.initialize(directory.resolve("seed"), march, true)
        val zone = west()
        fun draft(name: String, expected: Int): RevisionDraft {
            return RevisionDraft(
                name, expected, march, Cron.compile("55 1 10 3 *"), zone.zoneId, zone.version, zone.sha256,
                GapPolicy.SKIP, FoldPolicy.BOTH, Lateness(LatenessMode.ALL),
                ActionSpec("record", name, "seed"), RetryPolicy(1, 1000),
            )
        }
        val failed = SeedPack(listOf(zone), listOf(draft("good", 0), draft("last", 1)))
        assertThrows(IllegalStateException::class.java) { state.seed.install(failed, 0, march) }
        assertTrue(state.zones.bindings().isEmpty())
        assertEquals(0L, state.journal.read { it.eventHead() })
        val fixed = SeedPack(listOf(zone), listOf(draft("good", 0), draft("last", 0)))
        val saved = state.seed.install(fixed, 0, march)
        assertEquals(2L, saved.after)
        assertEquals(1, saved.installed.size)
        assertThrows(IllegalStateException::class.java) { state.seed.install(fixed, 0, march) }
        assertEquals(2L, state.journal.read { it.eventHead() })
    }

    @Test
    fun eventPagePinsVisibilityAndKeepsTokenPrivate() {
        val state = dueWork(directory.resolve("events"), listOf("first", "next"))
        val first = state.claims.acquire("work", 1000)!!
        val page = state.journal.read { it.eventPage(EventFilter(limit = 1, schedule = "first")) }
        assertTrue(page.more)
        assertEquals(JournalEventKind.REVISION_PUBLISHED, page.items.single().kind)
        state.drain.close("close", 0, 10)
        val continued = state.journal.read { it.eventPage(EventFilter(page.next, page.through, 2, schedule = "first")) }
        val grant = continued.items.single()
        assertEquals(JournalEventKind.CLAIM_GRANTED, grant.kind)
        assertFalse(grant.details.toString().contains(first.claim.token))
        assertEquals(page.through, continued.next)
        assertFalse(continued.more)
        assertTrue(state.journal.read { it.eventHead() } > page.through)
        state.journal.audit(state.effects)
    }
}
