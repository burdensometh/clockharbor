package clockharbor

import clockharbor.executor.ExecuteAction
import clockharbor.journal.*
import clockharbor.service.RuntimeState
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class V1CodecTest {
    @TempDir lateinit var directory: Path

    @Test
    fun restoresUncommittedJournalReceiptAndClosedDrainFromV1() {
        val state = dueWork(directory.resolve("live"))
        val work = state.claims.acquire("one", 2000)!!
        val time = stamp("2024-03-10T07:00:00Z")
        ExecuteAction(state.claims, state.effects, actualNow = { time }).run(work.claim.key, work.claim.token)
        val fault = RuntimeState.open(state.home, afterBarrier = { error("drain reply interrupted") })
        assertThrows(IllegalStateException::class.java) { fault.drain.close("barrier", 0, 10) }
        val codec = V1Codec()
        val before = directory.resolve("before.jsonl")
        val after = directory.resolve("after.jsonl")
        val output = codec.export(state.journal, state.effects, before)
        val restoredPath = directory.resolve("restored")
        assertEquals(output, codec.restore(before, restoredPath))
        val reopened = RuntimeState.open(restoredPath)
        assertEquals(output, codec.export(reopened.journal, reopened.effects, after))
        assertArrayEquals(Files.readAllBytes(before), Files.readAllBytes(after))
        assertNull(reopened.claims.acquire("another", 2000))
        assertEquals(1, reopened.claims.reconcile(null, 5).receipts.size)
        assertEquals(time, reopened.journal.read { it.receipt(work.claim.key) }?.effect?.firedAt)
        assertEquals(0, reopened.claims.reconcile(null, 5).receipts.size)
    }

    @Test
    fun interruptedOrInvalidImportDoesNotActivateTarget() {
        val state = dueWork(directory.resolve("source"))
        val codec = V1Codec()
        val source = directory.resolve("source-v1.jsonl")
        codec.export(state.journal, state.effects, source)
        val destination = directory.resolve("destination")
        assertThrows(IllegalStateException::class.java) {
            codec.restore(source, destination) { error("fault before rename") }
        }
        assertFalse(Files.exists(destination))
        val bad = directory.resolve("missing-footer.jsonl")
        val previous = Files.readString(source)
        Files.writeString(bad, previous.trimEnd().substringBeforeLast('\n') + "\n")
        assertThrows(IllegalArgumentException::class.java) { codec.restore(bad, destination) }
        assertFalse(Files.exists(destination))
        codec.restore(source, destination)
        assertThrows(IllegalArgumentException::class.java) { codec.restore(source, destination) }
        assertEquals(1, RuntimeState.open(destination).journal.read { it.occurrences(null, 4) }.size)
    }

    @Test
    fun planDrainRowsRoundTripThroughChronicleAndKeepGateClosed() {
        val state = dueWork(directory.resolve("plan-live"), listOf("drained", "open"))
        state.planDrain.close("drained", "plan-barrier", 0, 10)
        state.planDrain.resume("drained", 1)
        state.planDrain.close("drained", "second-barrier", 0, 10)
        val codec = V1Codec()
        val source = directory.resolve("plan-v1.jsonl")
        val output = codec.export(state.journal, state.effects, source)
        val restoredPath = directory.resolve("plan-restored")
        assertEquals(output, codec.restore(source, restoredPath))
        val reopened = RuntimeState.open(restoredPath)
        val gate = reopened.journal.read { it.planDrainState("drained") }
        assertEquals(3L, gate.epoch)
        assertTrue(gate.closed)
        // The drained plan stays blocked; the other plan still dispatches.
        val onlyOpen = reopened.claims.acquire("worker", 2000)
        assertNotNull(onlyOpen)
        assertEquals("open", onlyOpen!!.claim.key.scheduleId)
        assertNull(reopened.claims.acquire("worker", 2000))
        assertEquals("drained", reopened.planDrain.resume("drained", 3).schedule)
        assertNotNull(reopened.claims.acquire("worker", 2000))
        reopened.journal.audit(reopened.effects)
    }

    @Test
    fun strictV1RejectsDuplicateKeysAndNonObjects() {
        assertThrows(IllegalArgumentException::class.java) { V1Json.objectText("""{"a":1,"a":2}""") }
        assertThrows(IllegalArgumentException::class.java) { V1Json.objectText("[1]") }
        assertEquals(1L, V1Json.objectText("""{"a":1}""").integer("a"))
    }
}
