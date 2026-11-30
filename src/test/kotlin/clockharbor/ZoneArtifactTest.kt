package clockharbor

import clockharbor.calendar.Cron
import clockharbor.calendar.FoldPolicy
import clockharbor.calendar.GapPolicy
import clockharbor.calendar.RevisionDraft
import clockharbor.journal.*
import clockharbor.planner.Occurrence
import clockharbor.planner.SeedPack
import clockharbor.service.RuntimeState
import clockharbor.zones.*
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class ZoneArtifactTest {
    @TempDir lateinit var directory: Path

    private fun equivalentVersion(version: String): ZoneSnapshot {
        val base = west()
        return ZoneSnapshot(base.zoneId, version, base.from, base.until, base.initialOffsetMinutes, base.transitions)
    }

    @Test
    fun v2ArtifactIsSelfVerifyingAndKeepsBindingApartFromRules() {
        val first = equivalentVersion("fixtureA")
        val second = equivalentVersion("fixtureB")
        assertEquals(first.rulesSha256, second.rulesSha256, "identical rules must share a rules digest")
        assertNotEquals(first.sha256, second.sha256, "each version keeps its own binding digest")

        val encoded = V1Json.zone(first)
        assertEquals("clockharbor-zone-v2", encoded.string("format"))
        assertEquals(first.sha256, encoded.string("sha256"))
        assertEquals(first.rulesSha256, encoded.string("rulesSha256"))
        // Verification needs no journal: canonical text yields both digests on its own.
        assertEquals(first.sha256, V1Json.readZone(encoded).sha256)
        assertEquals(first.rulesSha256, ZoneArtifact.rulesDigest(V1Json.readZone(encoded)))

        val wrongRules = V1Json.zone(first).apply { addProperty("rulesSha256", second.rulesSha256.reversed()) }
        assertThrows(IllegalArgumentException::class.java) { V1Json.readZone(wrongRules) }
        val drifted = V1Json.zone(first).apply { addProperty("initialOffsetMinutes", -280) }
        assertThrows(IllegalArgumentException::class.java) { V1Json.readZone(drifted) }

        // Legacy payloads still read, but are upgraded by the writer.
        val legacy = V1Json.readZone(V1Json.objectText(V1Json.legacyZone(first).toString()))
        assertEquals(first.sha256, legacy.sha256)
    }

    @Test
    fun sameVersionWithAnotherDigestCannotOverwriteTheBinding() {
        val state = initialized(directory.resolve("binding"))
        val key = ZoneKey("Fixture/West", "fixtureA")
        val original = state.journal.read { it.loadZone(key) }!!
        val conflicting = ZoneSnapshot("Fixture/West", "fixtureA", original.from, original.until, -270, emptyList())
        assertNotEquals(original.sha256, conflicting.sha256)
        assertThrows(IllegalArgumentException::class.java) { state.zones.register(conflicting) }
        assertEquals(original.sha256, state.journal.read { it.loadZone(key) }!!.sha256)
        assertEquals(listOf(ZoneBinding(key, original.sha256)), state.zones.bindings())

        val draft = RevisionDraft(
            "conflict", 0, march, Cron.compile("55 1 10 3 *"), conflicting.zoneId, conflicting.version,
            conflicting.sha256, GapPolicy.SKIP, FoldPolicy.BOTH,
            clockharbor.calendar.Lateness(clockharbor.calendar.LatenessMode.ALL),
            clockharbor.calendar.ActionSpec("record", "conflict", "seed"), clockharbor.calendar.RetryPolicy(1, 1000),
        )
        assertThrows(IllegalArgumentException::class.java) {
            state.seed.install(SeedPack(listOf(conflicting), listOf(draft)), 0, march)
        }
        assertTrue(state.zones.bindings().all { it.sha256 == original.sha256 })
        assertEquals(0L, state.journal.read { it.eventHead() })
    }

    @Test
    fun twoVersionsWithEqualOffsetsRemainDistinctBindings() {
        val state = initialized(directory.resolve("twins"))
        val second = equivalentVersion("fixtureA2")
        state.zones.register(second)
        assertEquals(2, state.zones.bindings().size)
        publish(state, "one", "55 1 10 3 *")
        publish(state, "two", "55 1 10 3 *", effective = march + 60_000, expected = 0, zone = second)
        val rows = state.journal.read { it.revisions() }
        assertEquals(
            listOf("fixtureA", "fixtureA2"),
            rows.sortedBy { it.publication }.map { it.draft.zoneVersion },
        )
        for (revision in rows) {
            val loaded = state.zones.load(ZoneBinding(ZoneKey(revision.draft.zoneId, revision.draft.zoneVersion), revision.draft.zoneSha256))
            assertEquals(revision.draft.zoneSha256, loaded.sha256)
        }
    }

    @Test
    fun legacyChronicleMigratesPayloadsAndStaysReadableAsV1() {
        val source = Path.of("fixtures", "chronicle-v1.jsonl").toAbsolutePath()
        assertTrue(Files.isRegularFile(source), "committed chronicle fixture is missing")
        val codec = V1Codec()
        val restored = directory.resolve("legacy-restored")
        val report = codec.restore(source, restored)
        assertEquals(48L, report.rows)

        val reopened = RuntimeState.open(restored)
        val expected = mapOf(
            ZoneKey("Fixture/HarborEast", "fixture2024a") to
                "3d653bab80b9171b69d73ffdd9c5bcba18308e1170ef764afd1e45d6321fdb19",
            ZoneKey("Fixture/HarborWest", "fixture2024a") to
                "e1e1702fea364c2095ea27ee1fc0edb196f2ff803fbaa934ba07880d7787c419",
            ZoneKey("Fixture/HarborWest", "fixture2024b") to
                "b9a6547a39574c99171b86873ec4e44e6573b5462f893f5d017a8238ac7f8b6f",
        )
        assertEquals(expected, reopened.zones.bindings().associate { it.key to it.sha256 })

        val payloads = reopened.journal.exclusive { db ->
            db.query("SELECT payload FROM zones ORDER BY zone_id,version") { getString(1) }
        }
        assertTrue(payloads.all { V1Json.objectText(it).string("format") == "clockharbor-zone-v2" })
        assertTrue(payloads.all { V1Json.objectText(it).string("rulesSha256").isNotEmpty() })

        val exported = directory.resolve("migrated-v1.jsonl")
        codec.export(reopened.journal, reopened.effects, exported)
        assertEquals("chronicle-v1", V1Json.objectText(Files.readString(exported).lineSequence().first()).string("format"))

        val again = directory.resolve("migrated-again")
        codec.restore(exported, again)
        val twice = directory.resolve("migrated-twice.jsonl")
        codec.export(RuntimeState.open(again).journal, RuntimeState.open(again).effects, twice)
        assertArrayEquals(Files.readAllBytes(exported), Files.readAllBytes(twice))
    }

    @Test
    fun migrationKeepsOccurrencesLocalLabelsAndPreviews() {
        val home = directory.resolve("history")
        val state = dueWork(home, listOf("plain", "fold"))
        publish(state, "fold", "30 1 3 11 *", effective = march + 60_000, expected = 1)
        val foldFrom = stamp("2024-11-03T05:00:00Z")
        val foldUntil = stamp("2024-11-03T07:00:00Z")
        val beforeRows: List<Occurrence> = state.journal.read { it.occurrences(null, 1000) }
        val beforePreview = state.preview.run("fold", foldFrom, foldUntil, 10, null)
        val beforeTrace = state.trace.explain("fold", "2024-11-03T01:30", null)
        val beforeLabel = ZoneResolver(west()).actualLabel(stamp("2024-11-03T06:30:00Z"))
        assertTrue(beforeRows.isNotEmpty())

        // Put the embedded payloads back into legacy form, then reopen.
        state.journal.exclusive { db ->
            val zones = db.query("SELECT * FROM zones") { getString("zone_id") to getString("version") }
            for ((zoneId, version) in zones) {
                val snapshot = state.journal.read { it.loadZone(ZoneKey(zoneId, version)) }!!
                db.update(
                    "UPDATE zones SET payload=? WHERE zone_id=? AND version=?",
                    V1Json.legacyZone(snapshot).toString(), zoneId, version,
                )
            }
        }
        val legacyPayloads = state.journal.exclusive { db ->
            db.query("SELECT payload FROM zones") { getString(1) }
        }
        assertTrue(legacyPayloads.all { V1Json.objectText(it).string("format") == "clockharbor-zone-v1" })

        val reopened = RuntimeState.open(home)
        val migrated = reopened.journal.exclusive { db ->
            db.query("SELECT payload FROM zones") { getString(1) }
        }
        assertTrue(migrated.all { V1Json.objectText(it).string("format") == "clockharbor-zone-v2" })

        assertEquals(beforeRows, reopened.journal.read { it.occurrences(null, 1000) })
        assertEquals(beforePreview, reopened.preview.run("fold", foldFrom, foldUntil, 10, null))
        val afterTrace = reopened.trace.explain("fold", "2024-11-03T01:30", null)
        // Cron carries no structural equality, so compare the decision-bearing fields.
        assertEquals(beforeTrace.schedule, afterTrace.schedule)
        assertEquals(beforeTrace.label, afterTrace.label)
        assertEquals(beforeTrace.publication, afterTrace.publication)
        assertEquals(
            beforeTrace.choices.map { it.revision.number to it.candidates },
            afterTrace.choices.map { it.revision.number to it.candidates },
        )
        assertEquals(beforeLabel, ZoneResolver(reopened.zones.load(ZoneBinding(ZoneKey("Fixture/West", "fixtureA"), west().sha256))).actualLabel(stamp("2024-11-03T06:30:00Z")))
        assertEquals(2, reopened.journal.read { it.revisions("fold") }.size)
    }

    @Test
    fun interruptedMigrationRestoreKeepsTargetAbsentAndArchiveReadable() {
        val source = Path.of("fixtures", "chronicle-v1.jsonl").toAbsolutePath()
        val codec = V1Codec()
        val destination = directory.resolve("faulted")
        assertThrows(IllegalStateException::class.java) {
            codec.restore(source, destination) { error("faulted before publish") }
        }
        assertFalse(Files.exists(destination))
        val ok = directory.resolve("ok")
        codec.restore(source, ok)
        val exported = directory.resolve("ok.jsonl")
        codec.export(RuntimeState.open(ok).journal, RuntimeState.open(ok).effects, exported)
        val reread = directory.resolve("reread")
        assertEquals(48L, codec.restore(exported, reread).rows)
    }

    @Test
    fun interruptedPublicationKeepsOldStateAndStillExportsReadableV1() {
        val home = directory.resolve("publish-fault")
        val state = dueWork(home, listOf("stable"))
        val before = directory.resolve("before.jsonl")
        val codec = V1Codec()
        val first = codec.export(state.journal, state.effects, before)

        // A revision that references a different artifact for the same version is refused before
        // the publication reference is committed.
        val original = state.journal.read { it.loadZone(ZoneKey("Fixture/West", "fixtureA")) }!!
        val forged = ZoneSnapshot(original.zoneId, original.version, original.from, original.until, -270, emptyList())
        assertThrows(IllegalArgumentException::class.java) {
            publish(state, "unstable", "55 1 10 3 *", expected = 1, zone = forged)
        }
        assertNull(state.journal.read { it.revision("unstable", 1) })
        assertEquals(1L, state.journal.read { it.publication() })
        assertEquals(1, state.journal.read { it.revisions("stable") }.size)

        // The old state still exports as a byte-identical, readable chronicle-v1.
        val after = directory.resolve("after.jsonl")
        val second = codec.export(state.journal, state.effects, after)
        assertEquals(first, second)
        assertArrayEquals(Files.readAllBytes(before), Files.readAllBytes(after))
        assertEquals("chronicle-v1", V1Json.objectText(Files.readString(after).lineSequence().first()).string("format"))

        val restored = directory.resolve("publish-restored")
        assertEquals(first, codec.restore(after, restored))
        val reopened = RuntimeState.open(restored)
        assertEquals(1L, reopened.journal.read { it.publication() })
        assertTrue(V1Json.objectText(
            reopened.journal.exclusive { db -> checkNotNull(db.one("SELECT payload FROM zones LIMIT 1") { getString(1) }) },
        ).string("format").startsWith("clockharbor-zone-v2"))
    }

    @Test
    fun chronicleWithTwoDigestsForOneVersionIsRejected() {
        val source = Path.of("fixtures", "chronicle-v1.jsonl").toAbsolutePath()
        val codec = V1Codec()
        val tampered = directory.resolve("duplicate-zone.jsonl")
        val lines = Files.readAllLines(source)
        val westA = lines.single { it.contains("\"zone_id\":\"Fixture/HarborWest\",\"version\":\"fixture2024a\"") }

        // A second row claims the same zone/version with different rules and therefore another
        // binding digest. The archive digest is rebuilt so only the duplicated binding is wrong.
        val conflicting = ZoneSnapshot(
            "Fixture/HarborWest", "fixture2024a", march, stamp("2025-01-01T00:00:00Z"), -270, emptyList(),
        )
        val forged = record(
            "table" to "zones",
            "row" to record(
                "zone_id" to conflicting.zoneId, "version" to conflicting.version,
                "digest" to conflicting.sha256, "payload" to V1Json.legacyZone(conflicting).toString(),
            ),
        ).toString()
        val body = lines.drop(1).dropLast(1).toMutableList()
        body.add(body.indexOf(westA) + 1, forged)
        val digest = clockharbor.journal.LinesDigest()
        val rebuilt = StringBuilder()
        for (line in listOf(lines.first()) + body) {
            digest.include(line)
            rebuilt.append(line).append('\n')
        }
        rebuilt.append(record("footer" to true, "rows" to body.size.toLong(), "sha256" to digest.finish()))
        rebuilt.append('\n')
        Files.writeString(tampered, rebuilt.toString())

        val destination = directory.resolve("duplicate-restored")
        assertThrows(RuntimeException::class.java) { codec.restore(tampered, destination) }
        assertFalse(Files.exists(destination))
    }
}
