package clockharbor

import clockharbor.claims.Completion
import clockharbor.claims.WorkOutcome
import clockharbor.executor.ExecuteAction
import clockharbor.executor.ExecuteResult
import clockharbor.journal.*
import clockharbor.planner.OccurrenceState
import clockharbor.service.RuntimeState
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class PlanDrainTest {
    @TempDir lateinit var directory: Path
    private val actual = stamp("2024-03-10T07:00:00Z")

    private fun execute(runtime: RuntimeState, key: clockharbor.planner.OccurrenceKey, token: String): String {
        val action = ExecuteAction(runtime.claims, runtime.effects, actualNow = { actual })
        val effect = (action.run(key, token) as ExecuteResult.Committed).effect
        return effect.receiptId
    }

    @Test
    fun planBarrierBlocksOnlyThatPlanWhileOthersStillClaim() {
        val runtime = dueWork(directory.resolve("isolation"), listOf("blocked", "open"))
        val report = runtime.planDrain.close("blocked", "close-blocked", 0, 10)
        assertEquals(1L, report.requestEpoch)
        assertEquals(0L, report.pending)
        assertFalse(report.timedOut)
        assertTrue(runtime.journal.read { it.planDrainState("blocked").closed })

        // The open plan remains dispatchable while the blocked plan's row stays READY.
        val work = runtime.claims.acquire("worker", 2000)
        assertNotNull(work)
        assertEquals("open", work!!.claim.key.scheduleId)
        assertEquals(
            Completion.FIRED,
            runtime.claims.complete(work.claim.key, work.claim.token, WorkOutcome.Reported(execute(runtime, work.claim.key, work.claim.token))).state,
        )
        assertNull(runtime.claims.acquire("worker", 2000))
        val blocked = runtime.journal.read { tx -> tx.occurrences(null, 10, "blocked").single() }
        assertEquals(OccurrenceState.READY, blocked.state)
    }

    @Test
    fun planBarrierRejectsRetakeoverButKeepsExistingClaimRenewableAndCompletable() {
        val runtime = dueWork(directory.resolve("existing"), listOf("draining", "other"))
        val work = runtime.claims.acquire("worker", 2000)!!
        assertEquals("draining", work.claim.key.scheduleId)
        val timeout = runtime.planDrain.close("draining", "close", 0, 10)
        assertTrue(timeout.timedOut)
        assertEquals(1L, timeout.pending)
        assertEquals(listOf(work.claim.key), timeout.keys)

        // A new claim must not take over the still-valid lease on the draining plan.
        // Since the other plan is unaffected, the worker receives its row instead.
        val jumped = runtime.claims.acquire("another", 2000)
        assertNotNull(jumped)
        assertEquals("other", jumped!!.claim.key.scheduleId)
        // The other plan is unaffected across a process restart as well.
        val other = RuntimeState.open(runtime.home).claims.acquire("other-worker", 2000)
        assertNull(other)

        // Renewal and completion of the pre-barrier claim still work.
        assertEquals(march + 3000, runtime.claims.renew(work.claim.key, work.claim.token, 3000)?.leaseUntil)
        assertEquals(
            Completion.FIRED,
            runtime.claims.complete(work.claim.key, work.claim.token, WorkOutcome.Reported(execute(runtime, work.claim.key, work.claim.token))).state,
        )

        val drained = runtime.planDrain.close("draining", "close", 100, 10)
        assertEquals(0L, drained.pending)
        assertFalse(drained.timedOut)
    }

    @Test
    fun expiredLeaseUnderPlanBarrierIsSettledByReconcileInsteadOfRetakeover() {
        val runtime = dueWork(directory.resolve("expired"), listOf("stuck"))
        val work = runtime.claims.acquire("worker", 1000)!!
        runtime.planDrain.close("stuck", "close", 0, 10)
        // The child effect lands while the lease is still valid; the reply is then lost.
        val effect = (ExecuteAction(runtime.claims, runtime.effects, actualNow = { actual })
            .run(work.claim.key, work.claim.token) as ExecuteResult.Committed).effect
        runtime.advance(march + 1000)
        // The expired lease cannot be retaken while the plan barrier is closed.
        assertNull(runtime.claims.acquire("runner", 1000))
        // Trusted effect evidence still settles the in-flight key through reconciliation.
        val page = runtime.claims.reconcile(null, 10)
        assertEquals(1, page.receipts.size)
        assertEquals(effect.receiptId, page.receipts.single().effect.receiptId)
        assertEquals(OccurrenceState.FIRED, runtime.journal.read { it.occurrence(work.claim.key) }!!.state)
    }

    @Test
    fun planDrainStateSurvivesRestartAndResumeReopensOnlyThatPlan() {
        val home = directory.resolve("restart")
        val runtime = dueWork(home, listOf("first", "second"))
        runtime.planDrain.close("first", "close", 0, 10)
        val reopened = RuntimeState.open(home)
        assertTrue(reopened.journal.read { it.planDrainState("first").closed })
        // The second plan can still start after the restart.
        assertEquals("second", reopened.claims.acquire("worker", 2000)?.claim?.key?.scheduleId)

        // Repeating the same request ID reports the original epoch without changing state.
        val duplicate = reopened.planDrain.close("first", "close", 0, 10)
        assertEquals(1L, duplicate.requestEpoch)
        assertTrue(duplicate.state.closed)

        val conflict = assertThrows(IllegalStateException::class.java) {
            reopened.planDrain.resume("first", 0)
        }
        assertTrue(conflict.message!!.contains("epoch conflict"))
        val resumed = reopened.planDrain.resume("first", 1)
        assertEquals(2L, resumed.epoch)
        assertFalse(resumed.closed)
        val claimed = reopened.claims.acquire("worker", 2000)
        assertNotNull(claimed)
        assertEquals("first", claimed!!.claim.key.scheduleId)
    }

    @Test
    fun globalBarrierStillConstrainsResumedPlans() {
        val runtime = dueWork(directory.resolve("global"), listOf("alpha", "beta"))
        runtime.planDrain.close("alpha", "close-alpha", 0, 10)
        runtime.drain.close("global-close", 0, 10)
        runtime.planDrain.resume("alpha", 1)
        // Plan-level gate is open again, but the global gate still blocks every claim.
        assertFalse(runtime.journal.read { it.planDrainState("alpha").closed })
        assertNull(runtime.claims.acquire("worker", 2000))
        runtime.drain.resume(1)
        assertNotNull(runtime.claims.acquire("worker", 2000))
    }

    @Test
    fun retryBecomingDueUnderPlanBarrierStaysBlockedUntilResume() {
        val runtime = dueWork(directory.resolve("retry"), listOf("flaky", "steady"), attempts = 2)
        val work = runtime.claims.acquire("worker", 2000)!!
        assertEquals("flaky", work.claim.key.scheduleId)
        // A known no-effect result parks the row in READY with a future retry_at.
        assertEquals(
            Completion.RETRYABLE,
            runtime.claims.complete(work.claim.key, work.claim.token, WorkOutcome.NoEffect("known-no-write")).state,
        )
        runtime.planDrain.close("flaky", "close", 0, 10)
        runtime.advance(march + 1000)
        // Even once retry time arrives, the plan barrier blocks both retry and the steady plan takeover order...
        val steady = runtime.claims.acquire("runner", 2000)
        assertNotNull(steady)
        assertEquals("steady", steady!!.claim.key.scheduleId)
        assertNull(runtime.claims.acquire("runner", 2000))
        assertEquals(OccurrenceState.READY, runtime.journal.read { it.occurrence(work.claim.key) }!!.state)
        runtime.planDrain.resume("flaky", 1)
        val retried = runtime.claims.acquire("runner", 2000)
        assertNotNull(retried)
        assertEquals(work.claim.key, retried!!.claim.key)
        assertEquals(2, retried.claim.attempt)
    }

    @Test
    fun planBarrierRejectsUnknownScheduleAndRecordsAuditableEvents() {
        val runtime = dueWork(directory.resolve("events"), listOf("known"))
        assertThrows(IllegalStateException::class.java) {
            runtime.planDrain.close("missing", "request", 0, 10)
        }
        assertThrows(IllegalStateException::class.java) {
            runtime.planDrain.resume("missing", 0)
        }
        runtime.planDrain.close("known", "request", 0, 10)
        runtime.planDrain.resume("known", 1)
        val kinds = runtime.journal.read {
            it.eventPage(EventFilter(limit = 100, schedule = "known")).items.map { event -> event.kind }
        }
        assertEquals(JournalEventKind.PLAN_DRAIN_CLOSED, kinds[kinds.size - 2])
        assertEquals(JournalEventKind.PLAN_DRAIN_RESUMED, kinds.last())
        runtime.journal.audit(runtime.effects)
    }

    @Test
    fun restartWithOpenPlanBarrierStillReconcilesAndExposesState() {
        val home = directory.resolve("recover")
        val runtime = dueWork(home, listOf("planned"))
        val work = runtime.claims.acquire("worker", 2000)!!
        runtime.planDrain.close("planned", "close", 0, 10)
        val action = ExecuteAction(runtime.claims, runtime.effects, actualNow = { actual }, afterEffect = { error("lost reply") })
        assertThrows(IllegalStateException::class.java) { action.run(work.claim.key, work.claim.token) }

        val reopened = RuntimeState.open(home)
        assertTrue(reopened.journal.read { it.planDrainState("planned").closed })
        val report = reopened.planDrain.close("planned", "close", 1000, 10)
        assertEquals(1L, report.requestEpoch)
        assertEquals(0L, report.pending)
        assertEquals(OccurrenceState.FIRED, reopened.journal.read { it.occurrence(work.claim.key) }!!.state)
        reopened.journal.audit(reopened.effects)
    }
}
