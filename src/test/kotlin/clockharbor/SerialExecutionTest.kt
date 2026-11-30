package clockharbor

import clockharbor.calendar.Execution
import clockharbor.calendar.MINUTE_MILLIS
import clockharbor.claims.WorkOutcome
import clockharbor.executor.ExecuteAction
import clockharbor.executor.ExecuteResult
import clockharbor.journal.*
import clockharbor.planner.OccurrenceState
import clockharbor.service.RuntimeState
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class SerialExecutionTest {
    @TempDir lateinit var directory: Path

    private fun state(home: Path, serial: Set<String>, parallel: Set<String>): RuntimeState {
        val runtime = initialized(home)
        for (name in serial) {
            publish(runtime, name, "* * * * *", execution = Execution.SERIAL)
        }
        for (name in parallel) {
            publish(runtime, name, "* * * * *", execution = Execution.PARALLEL)
        }
        val total = serial.size + parallel.size
        // Materialize two minute windows so each plan owns two due occurrences in due order.
        runtime.advance(march + MINUTE_MILLIS)
        var appended = 0
        repeat(2) {
            appended += runtime.sweep.step(runtime.now(), 64, 1).appended
        }
        check(appended == total * 2) { "expected ${total * 2} occurrences, got $appended" }
        return runtime
    }

    private fun RuntimeState.readyKeys(): List<String> =
        journal.read { it.occurrences(null, 100) }
            .filter { it.state == OccurrenceState.READY }
            .map { it.key.external() }
            .sorted()

    @Test
    fun serialPlanQueuesWhileOtherPlansStillClaim() {
        val runtime = state(directory.resolve("queue"), serial = setOf("serial-a"), parallel = setOf("parallel-b"))
        // Global earliest-due order breaks the tie by schedule id; the parallel plan comes first.
        val first = runtime.claims.acquire("worker-1", 5000)!!
        assertEquals("parallel-b", first.claim.key.scheduleId)

        val second = runtime.claims.acquire("worker-2", 5000)!!
        assertEquals("serial-a", second.claim.key.scheduleId)

        // The parallel plan may keep taking its own work; the serial plan's sibling stays queued.
        val third = runtime.claims.acquire("worker-3", 5000)!!
        assertEquals("parallel-b", third.claim.key.scheduleId)
        val fourth = runtime.claims.acquire("worker-4", 5000)
        assertNull(fourth)
        assertEquals(3L, runtime.journal.read { it.activeCount() })
        assertTrue(
            runtime.readyKeys().single().startsWith("serial-a/"),
            "only the second occurrence of the serial plan remains queued",
        )
    }

    @Test
    fun parallelPlanStillRunsTwoOccurrencesConcurrently() {
        val runtime = state(directory.resolve("parallel"), serial = emptySet(), parallel = setOf("parallel-p"))
        val first = runtime.claims.acquire("worker-1", 5000)!!
        val second = runtime.claims.acquire("worker-2", 5000)!!
        assertEquals("parallel-p", first.claim.key.scheduleId)
        assertEquals("parallel-p", second.claim.key.scheduleId)
        assertNotEquals(first.claim.key, second.claim.key)
        assertEquals(2L, runtime.journal.read { it.activeCount() })
    }

    @Test
    fun twoWorkersRacingForOneSerialPlanStartOnlyOneOccurrence() {
        val runtime = state(directory.resolve("race"), serial = setOf("serial-r"), parallel = emptySet())
        val one = RuntimeState.open(runtime.home)
        val two = RuntimeState.open(runtime.home)
        val gate = CountDownLatch(1)
        Executors.newFixedThreadPool(2).use { tasks ->
            val first = tasks.submit<clockharbor.claims.ClaimWork?> {
                gate.await()
                one.claims.acquire("worker-a", 5000)
            }
            val second = tasks.submit<clockharbor.claims.ClaimWork?> {
                gate.await()
                two.claims.acquire("worker-b", 5000)
            }
            gate.countDown()
            val outcomes = listOfNotNull(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS))
            assertEquals(1, outcomes.size)
            assertEquals(1, outcomes.single().claim.attempt)
            assertEquals(1L, runtime.journal.read { it.activeCount() })
        }
    }

    @Test
    fun serialPlanKeepsDueOrderWithinItsExecutionGroup() {
        val home = directory.resolve("order")
        val runtime = initialized(home)
        publish(runtime, "serial-o", "* * * * *", attempts = 1, execution = Execution.SERIAL)
        publish(runtime, "parallel-o", "* * * * *", execution = Execution.PARALLEL)
        runtime.advance(march + MINUTE_MILLIS)
        var appended = 0
        repeat(2) {
            appended += runtime.sweep.step(runtime.now(), 64, 1).appended
        }
        check(appended == 4)
        val keysByDue = journalDueOrder(runtime, "serial-o")
        assertEquals(2, keysByDue.size)

        // Earliest due tie breaks by schedule id, so the parallel plan's first occurrence leads.
        val parallelFirst = runtime.claims.acquire("worker-1", 5000)!!
        assertEquals("parallel-o", parallelFirst.claim.key.scheduleId)
        // Once that is held, the still-open serial gate lets the due-earliest serial occurrence
        // move ahead of the parallel plan's second occurrence.
        val first = runtime.claims.acquire("worker-2", 5000)!!
        assertEquals(keysByDue.first(), first.claim.key)
        // While the first serial occurrence runs, its due-order successor cannot interleave and
        // the parallel plan is still free to claim.
        val parallelSecond = runtime.claims.acquire("worker-3", 5000)!!
        assertEquals("parallel-o", parallelSecond.claim.key.scheduleId)
        assertNull(runtime.claims.acquire("worker-4", 5000))
        // A single-attempt plan turns the known no-effect result terminal and releases the gate.
        assertEquals(
            clockharbor.claims.Completion.FAILED,
            runtime.claims.complete(first.claim.key, first.claim.token, WorkOutcome.NoEffect("known-no-write")).state,
        )
        val next = runtime.claims.acquire("worker-5", 5000)!!
        assertEquals(keysByDue.last(), next.claim.key)
        assertEquals("serial-o", next.claim.key.scheduleId)
    }

    @Test
    fun lostSerialClaimIsRecoveredUnderTheSameContractBeforeInterleaving() {
        val runtime = state(directory.resolve("lost"), serial = setOf("serial-l"), parallel = emptySet())
        val floor = runtime.now()
        val original = runtime.claims.acquire("worker-1", 1000)!!
        val originalKey = original.claim.key
        val actual = stamp("2024-03-10T07:00:00Z")

        // The worker vanishes. Until the lease expires the plan gate stays shut, so no
        // sibling occurrence can start and interleave.
        runtime.advance(floor + 999)
        assertNull(runtime.claims.acquire("worker-2", 1000))
        runtime.advance(floor + 1000)

        // Lease expiry hands the same occurrence (same key, next attempt) to the recovery worker;
        // the sibling still cannot start because the recovered claim owns the gate.
        val recovered = runtime.claims.acquire("worker-2", 1000)!!
        assertEquals(originalKey, recovered.claim.key)
        assertEquals(2, recovered.claim.attempt)
        assertNull(runtime.claims.acquire("worker-3", 1000))

        val executor = ExecuteAction(runtime.claims, runtime.effects, actualNow = { actual })
        val effect = (executor.run(recovered.claim.key, recovered.claim.token) as ExecuteResult.Committed).effect
        val completion = runtime.claims.complete(
            recovered.claim.key, recovered.claim.token, WorkOutcome.Reported(effect.receiptId),
        )
        assertEquals(clockharbor.claims.Completion.FIRED, completion.state)

        // Only after recovery completes may the next occurrence of the same plan begin.
        val next = runtime.claims.acquire("worker-4", 1000)!!
        assertEquals("serial-l", next.claim.key.scheduleId)
        assertNotEquals(originalKey, next.claim.key)
    }

    @Test
    fun reconcileReclaimsOrphanedEffectBeforeSerialPlanContinues() {
        val runtime = state(directory.resolve("reconcile"), serial = setOf("serial-c"), parallel = emptySet())
        val claim = runtime.claims.acquire("worker-1", 2000)!!
        val actual = stamp("2024-03-10T07:00:00Z")
        // Effect committed in the independent ledger, but the reply was lost.
        ExecuteAction(runtime.claims, runtime.effects, actualNow = { actual })
            .run(claim.claim.key, claim.claim.token)
        assertNull(runtime.journal.read { it.receipt(claim.claim.key) })

        // While the claim is active the gate stays closed: no sibling can interleave.
        assertNull(runtime.claims.acquire("worker-2", 2000))

        val page = runtime.claims.reconcile(null, 10)
        assertEquals(1, page.receipts.size)
        assertEquals(claim.claim.key, page.receipts.single().effect.key)
        assertEquals(OccurrenceState.FIRED, runtime.journal.read { it.occurrence(claim.claim.key) }!!.state)

        // Reconciliation closed the gate; the queued sibling now starts in due order.
        val next = runtime.claims.acquire("worker-2", 2000)!!
        assertEquals("serial-c", next.claim.key.scheduleId)
        assertNotEquals(claim.claim.key, next.claim.key)
    }

    @Test
    fun executionStrategyRoundTripsThroughV1DraftAndDefaultsToParallel() {
        val serial = publishAndRead(directory.resolve("codec-serial"), Execution.SERIAL)
        assertEquals(Execution.SERIAL, serial.execution)
        val encoded = V1Json.draft(serial)
        encoded.remove("execution") // a document produced before this feature existed
        assertEquals(Execution.PARALLEL, V1Json.readDraft(encoded).execution)
        assertEquals(Execution.SERIAL, V1Json.readDraft(V1Json.draft(serial)).execution)
    }

    @Test
    fun legacyRevisionPayloadWithoutExecutionKeyRunsParallel() {
        val home = directory.resolve("legacy-db")
        val runtime = state(home, serial = setOf("legacy-plan"), parallel = emptySet())
        // Simulate a database written before the feature existed: strip the key from the
        // durable revision payload, then reopen the directory through the normal path.
        runtime.journal.write { tx ->
            val payload = tx.db.one("SELECT payload FROM revisions WHERE schedule=?", "legacy-plan") {
                getString(1)
            }!!
            val rewritten = V1Json.objectText(payload).apply { remove("execution") }.toString()
            check(tx.db.update("UPDATE revisions SET payload=? WHERE schedule=?", rewritten, "legacy-plan") == 1)
        }
        val reopened = RuntimeState.open(home)
        assertEquals(
            Execution.PARALLEL,
            reopened.journal.read { it.latestRevision("legacy-plan") }!!.draft.execution,
        )
        // With no serial gate, both ready occurrences of the one plan can be held at once.
        val first = reopened.claims.acquire("worker-1", 5000)!!
        val second = reopened.claims.acquire("worker-2", 5000)!!
        assertEquals("legacy-plan", first.claim.key.scheduleId)
        assertEquals("legacy-plan", second.claim.key.scheduleId)
        assertNotEquals(first.claim.key, second.claim.key)
    }

    private fun publishAndRead(home: Path, execution: Execution): clockharbor.calendar.RevisionDraft {
        val runtime = initialized(home)
        publish(runtime, "codec", "55 1 10 3 *", execution = execution)
        return runtime.journal.read { it.latestRevision("codec") }!!.draft
    }

    private fun journalDueOrder(runtime: RuntimeState, schedule: String): List<clockharbor.planner.OccurrenceKey> {
        return runtime.journal.read { tx ->
            tx.db.query(
                """
                SELECT * FROM occurrences WHERE schedule=? AND state='READY'
                ORDER BY due,schedule,revision,nominal,fold
                """,
                schedule, read = ::occurrenceRow,
            ).map { it.key }
        }
    }
}
