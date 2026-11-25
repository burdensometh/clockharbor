package clockharbor

import clockharbor.claims.Completion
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

class ClaimsTest {
    @TempDir lateinit var directory: Path
    private val actual = stamp("2024-03-10T07:00:00Z")

    @Test
    fun twoWorkersSameOccurrenceReceiveOneExecutableToken() {
        val one = dueWork(directory.resolve("shared"))
        val two = RuntimeState.open(one.home)
        val gate = CountDownLatch(1)
        Executors.newFixedThreadPool(2).use { tasks ->
            val first = tasks.submit<clockharbor.claims.ClaimWork?> {
                gate.await()
                one.claims.acquire("one", 1000)
            }
            val second = tasks.submit<clockharbor.claims.ClaimWork?> {
                gate.await()
                two.claims.acquire("two", 1000)
            }
            gate.countDown()
            val outcomes = listOfNotNull(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS))
            assertEquals(1, outcomes.size)
            assertEquals(1, outcomes.single().claim.attempt)
            assertEquals(1L, one.journal.read { it.activeCount() })
        }
    }

    @Test
    fun oldTokenCannotRenewLaunchOrCompleteAfterExpiry() {
        val runtime = dueWork(directory.resolve("fence"))
        val original = runtime.claims.acquire("same-worker", 1000)!!
        runtime.advance(march + 1000)
        val replacement = runtime.claims.acquire("same-worker", 1000)!!
        assertEquals(2, replacement.claim.attempt)
        assertNull(runtime.claims.renew(original.claim.key, original.claim.token, 1000))
        val executor = ExecuteAction(runtime.claims, runtime.effects, actualNow = { actual })
        assertEquals(ExecuteResult.InvalidClaim, executor.run(original.claim.key, original.claim.token))
        assertEquals(Completion.FENCED, runtime.claims.complete(original.claim.key, original.claim.token, WorkOutcome.NoEffect("late")).state)
        val effect = (executor.run(replacement.claim.key, replacement.claim.token) as ExecuteResult.Committed).effect
        val result = runtime.claims.complete(replacement.claim.key, replacement.claim.token, WorkOutcome.Reported(effect.receiptId))
        assertEquals(Completion.FIRED, result.state)
        assertEquals(actual, result.receipt?.effect?.firedAt)
        assertEquals(result, runtime.claims.complete(replacement.claim.key, replacement.claim.token, WorkOutcome.Reported(effect.receiptId)))
        assertEquals(1L, runtime.journal.read { it.lastReceiptSequence() })
    }

    @Test
    fun retryDelayAndAttemptCeilingAreDurable() {
        val runtime = dueWork(directory.resolve("retry"), attempts = 2)
        val first = runtime.claims.acquire("runner", 3000)!!
        val key = first.claim.key
        val failed = runtime.claims.complete(key, first.claim.token, WorkOutcome.NoEffect("known-no-write"))
        assertEquals(Completion.RETRYABLE, failed.state)
        runtime.advance(march + 999)
        assertNull(RuntimeState.open(runtime.home).claims.acquire("runner", 3000))
        runtime.advance(march + 1000)
        val second = RuntimeState.open(runtime.home).claims.acquire("runner", 3000)!!
        assertEquals(first.claim.key, second.claim.key)
        assertEquals(2, second.claim.attempt)
        assertEquals(Completion.FAILED, runtime.claims.complete(key, second.claim.token, WorkOutcome.NoEffect("known-no-write")).state)
        assertEquals(OccurrenceState.FAILED, runtime.journal.read { it.occurrence(key) }!!.state)
        assertNull(runtime.effects.find(key))
    }

    @Test
    fun effectAfterCommitButBeforeReplyIsRecoveredDuringDrain() {
        val home = directory.resolve("receipt")
        val runtime = dueWork(home, listOf("first", "next"))
        val first = runtime.claims.acquire("worker", 2000)!!
        val action = ExecuteAction(runtime.claims, runtime.effects, actualNow = { actual }, afterEffect = { error("lost reply") })
        assertThrows(IllegalStateException::class.java) { action.run(first.claim.key, first.claim.token) }
        assertNull(runtime.journal.read { it.receipt(first.claim.key) })
        val real = runtime.effects.find(first.claim.key)!!
        val barrier = RuntimeState.open(home, afterBarrier = { error("lost drain reply") })
        assertThrows(IllegalStateException::class.java) { barrier.drain.close("drain-request", 100, 10) }
        val recovered = RuntimeState.open(home)
        assertNull(recovered.claims.acquire("new", 2000))
        val status = recovered.drain.close("drain-request", 100, 10)
        assertEquals(1L, status.requestEpoch)
        assertEquals(0L, status.pending)
        assertEquals(real, recovered.journal.read { it.receipt(first.claim.key) }?.effect)
        assertNull(recovered.claims.acquire("new", 2000))
        assertEquals(2L, recovered.drain.resume(1).epoch)
        assertEquals("next", recovered.claims.acquire("new", 2000)?.claim?.key?.scheduleId)
        assertEquals(Completion.FENCED, recovered.claims.complete(first.claim.key, first.claim.token, WorkOutcome.Reported(real.receiptId)).state)
    }

    @Test
    fun drainTimeoutLeavesOldClaimRenewableAndNewClaimBlocked() {
        val runtime = dueWork(directory.resolve("drain"), listOf("claimed", "other"))
        val work = runtime.claims.acquire("worker", 2000)!!
        val result = runtime.drain.close("close", 0, 5)
        assertTrue(result.timedOut)
        assertEquals(listOf(work.claim.key), result.keys)
        assertNull(runtime.claims.acquire("another", 2000))
        assertEquals(march + 3000, runtime.claims.renew(work.claim.key, work.claim.token, 3000)?.leaseUntil)
        val action = ExecuteAction(runtime.claims, runtime.effects, actualNow = { actual })
        val effect = (action.run(work.claim.key, work.claim.token) as ExecuteResult.Committed).effect
        assertEquals(Completion.FIRED, runtime.claims.complete(work.claim.key, work.claim.token, WorkOutcome.Reported(effect.receiptId)).state)
        runtime.drain.resume(result.state.epoch)
        val retryOldCommand = runtime.drain.close("close", 0, 5)
        assertEquals(result.requestEpoch, retryOldCommand.requestEpoch)
        assertFalse(retryOldCommand.state.closed)
    }
}
