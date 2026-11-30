package clockharbor

import clockharbor.calendar.ActionContract
import clockharbor.calendar.ActionSpec
import clockharbor.calendar.Cron
import clockharbor.calendar.FoldPolicy
import clockharbor.calendar.GapPolicy
import clockharbor.calendar.Lateness
import clockharbor.calendar.LatenessMode
import clockharbor.calendar.RetryPolicy
import clockharbor.calendar.RevisionDraft
import clockharbor.claims.WorkOutcome
import clockharbor.executor.ExecuteAction
import clockharbor.executor.ExecuteResult
import clockharbor.journal.*
import clockharbor.planner.OccurrenceKey
import clockharbor.planner.SeedPack
import clockharbor.service.RuntimeState
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class ActionContractTest {
    @TempDir lateinit var directory: Path

    private fun draft(
        name: String,
        expected: Int,
        action: ActionSpec,
        effective: Long = march,
        zone: clockharbor.zones.ZoneSnapshot = west(),
        cron: String = "55 1 10 3 *",
    ): RevisionDraft {
        return RevisionDraft(
            name, expected, effective, Cron.compile(cron), zone.zoneId, zone.version, zone.sha256,
            GapPolicy.SKIP, FoldPolicy.BOTH, Lateness(LatenessMode.ALL), action, RetryPolicy(3, 1000),
        )
    }

    @Test
    fun legacyContractDigestMatchesRealArchiveBytes() {
        // The committed chronicle fixture binds these exact digests to the
        // legacy action object. A v1 action must reproduce them byte for byte.
        val gapSkip = ActionSpec("record", "gap-skip", "fixture")
        val late = ActionSpec("record", "late", "fixture")
        assertEquals(ActionContract.LEGACY, gapSkip.contractVersion)
        assertEquals("63a516d0df780537d11be7fe1aee5e432fdad335a08917a7e0dc5337f10b35e8", V1Json.actionDigest(gapSkip))
        assertEquals("3ff176edbfc0293f23e6de6db653c952c0f13bcc00b45a3281afa95fe0bc75c7", V1Json.actionDigest(late))
        // The canonical object keeps exactly the three legacy fields.
        assertEquals(
            """{"id":"record","subject":"gap-skip","text":"fixture"}""",
            V1Json.action(gapSkip).toString(),
        )
        val roundTrip = V1Json.readAction(V1Json.action(gapSkip))
        assertEquals(gapSkip, roundTrip)
    }

    @Test
    fun legacyReadsBackWithoutVersionField() {
        val action = V1Json.readAction(V1Json.objectText("""{"id":"record","subject":"s","text":"t"}"""))
        assertEquals(ActionContract.LEGACY, action.contractVersion)
        assertEquals(action.contractVersion, V1Json.actionContractVersion(V1Json.action(action)))
    }

    @Test
    fun newerContractIsDistinctEvenWithIdenticalParameters() {
        val legacy = ActionSpec("record", "same", "text")
        val v2 = ActionSpec("record", "same", "text", contractVersion = 2)
        assertNotEquals(V1Json.actionDigest(legacy), V1Json.actionDigest(v2))
        // Explicitly re-encoded parameters keep their own version.
        assertEquals(2, V1Json.readAction(V1Json.action(v2)).contractVersion)
        assertEquals(v2, V1Json.readAction(V1Json.action(v2)))
        assertEquals(
            """{"contractVersion":2,"id":"record","subject":"same","text":"text"}""",
            V1Json.action(v2).toString(),
        )
    }

    @Test
    fun unsupportedContractVersionIsRejectedOnRead() {
        val text = """{"contractVersion":7,"id":"record","subject":"s","text":"t"}"""
        assertThrows(IllegalArgumentException::class.java) {
            V1Json.readAction(V1Json.objectText(text))
        }
        assertEquals(
            "unsupported record action contract version: 7",
            assertThrows(IllegalArgumentException::class.java) {
                V1Json.readAction(V1Json.objectText(text))
            }.message,
        )
    }

    @Test
    fun newerRevisionExecutesAndFiresUnderItsOwnContract() {
        val state = initialized(directory.resolve("v2"))
        val v2Action = ActionSpec("record", "check", "clock fixture", contractVersion = 2)
        val draft = draft("check", 0, v2Action)
        val revision = state.publish.submit(draft, state.now())
        // The stored revision keeps the newer contract and its distinct digest.
        val reloaded = RuntimeState.open(state.home).journal.read { it.revision("check", 1) }!!
        assertEquals(2, reloaded.draft.action.contractVersion)
        assertEquals(V1Json.actionDigest(v2Action), revision.actionSha256)

        val sweep = state.sweep.step(state.now(), 16, 2)
        assertEquals(1, sweep.appended)
        val work = state.claims.acquire("worker", 2000)!!
        assertEquals(revision.actionSha256, work.occurrence.actionSha256)
        val actual = stamp("2024-03-10T07:00:00Z")
        val committed = ExecuteAction(state.claims, state.effects, actualNow = { actual })
            .run(work.claim.key, work.claim.token) as ExecuteResult.Committed
        val done = state.claims.complete(work.claim.key, work.claim.token, WorkOutcome.Reported(committed.effect.receiptId))
        assertEquals(clockharbor.claims.Completion.FIRED, done.state)
        assertEquals(1L, state.journal.audit(state.effects).observedReceipts)
    }

    @Test
    fun v1ArchiveStaysReadableIndependentlyOfNewerContract() {
        // Build a genuine v1 state and export it through the real codec.
        val live = initialized(directory.resolve("legacy-live"))
        publish(live, "legacy", "55 1 10 3 *")
        live.sweep.step(live.now(), 16, 2)
        val work = live.claims.acquire("w", 2000)!!
        val actual = stamp("2024-03-10T07:00:00Z")
        val effect = (ExecuteAction(live.claims, live.effects, actualNow = { actual })
            .run(work.claim.key, work.claim.token) as ExecuteResult.Committed).effect
        live.claims.complete(work.claim.key, work.claim.token, WorkOutcome.Reported(effect.receiptId))

        val codec = clockharbor.journal.V1Codec()
        val source = directory.resolve("legacy-v1.jsonl")
        val report = codec.export(live.journal, live.effects, source)
        val restored = directory.resolve("legacy-restored")
        assertEquals(report, codec.restore(source, restored))
        val reopened = RuntimeState.open(restored)
        val revision = reopened.journal.read { it.revision("legacy", 1) }!!
        assertEquals(ActionContract.LEGACY, revision.draft.action.contractVersion)
        // The restored legacy archive keeps its original 3-field digest.
        assertEquals(
            V1Json.actionDigest(ActionSpec("record", "legacy", "clock fixture")),
            revision.actionSha256,
        )
        assertEquals(report, codec.export(reopened.journal, reopened.effects, directory.resolve("legacy-v1-again.jsonl")))
    }

    @Test
    fun unsupportedVersionAnywhereRejectsWholeBatchAndInstallsNoZone() {
        val state = RuntimeState.initialize(directory.resolve("batch"), march, true)
        val zone = west()
        val good = draft("good", 0, ActionSpec("record", "good", "seed"), zone = zone)
        // A second, structurally legal entry whose action names an unsupported
        // contract. Construction succeeds; batch installation must reject it.
        val bad = draft("bad", 0, ActionSpec("record", "bad", "seed", contractVersion = 7), zone = zone)
        assertThrows(IllegalArgumentException::class.java) {
            state.seed.install(SeedPack(listOf(zone), listOf(good, bad)), 0, march)
        }
        // Nothing from the rejected batch committed: no zone, no revision, no event.
        assertTrue(state.zones.bindings().isEmpty())
        assertEquals(0L, state.journal.read { it.publication() })
        assertEquals(0L, state.journal.read { it.eventHead() })
        assertNull(state.journal.read { it.latestRevision("good") })
        assertNull(state.journal.read { it.latestRevision("bad") })
    }

    @Test
    fun supportedBatchPublishesEveryEntryTogether() {
        val state = RuntimeState.initialize(directory.resolve("batch-ok"), march, true)
        val zone = west()
        val legacy = draft("a", 0, ActionSpec("record", "a", "seed"), zone = zone)
        val modern = draft("b", 0, ActionSpec("record", "b", "seed", contractVersion = 2), zone = zone)
        val result = state.seed.install(SeedPack(listOf(zone), listOf(legacy, modern)), 0, march)
        assertEquals(2L, result.after)
        val a = state.journal.read { it.revision("a", 1) }!!
        val b = state.journal.read { it.revision("b", 1) }!!
        assertEquals(ActionContract.LEGACY, a.draft.action.contractVersion)
        assertEquals(2, b.draft.action.contractVersion)
        assertNotEquals(a.actionSha256, b.actionSha256)
    }

    @Test
    fun pendingEffectIdentityIsPerContract() {
        // Two occurrences under the same subject/text but different contracts
        // must produce different effect IDs even for the same logical action.
        val legacy = ActionSpec("record", "shared", "same text")
        val modern = ActionSpec("record", "shared", "same text", contractVersion = 2)
        val legacyDigest = V1Json.actionDigest(legacy)
        val modernDigest = V1Json.actionDigest(modern)
        val key = OccurrenceKey("shared", 1, "2024-03-10T02:30", 0)
        assertNotEquals(Effects.receiptID(key, legacyDigest), Effects.receiptID(key, modernDigest))
    }
}
