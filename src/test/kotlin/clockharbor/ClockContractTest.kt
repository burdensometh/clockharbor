package clockharbor

import clockharbor.claims.Completion
import clockharbor.claims.WorkOutcome
import clockharbor.executor.ExecuteAction
import clockharbor.executor.ExecuteResult
import clockharbor.executor.Worker
import clockharbor.executor.WorkerOptions
import clockharbor.journal.TimeSource
import clockharbor.journal.receipt
import clockharbor.service.RuntimeState
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class ClockContractTest {
    @TempDir lateinit var directory: Path

    private class MutableWall(start: Long) {
        val millis = AtomicLong(start)
    }

    private fun wallClock(start: Long): Pair<MutableWall, TimeSource> {
        val wall = MutableWall(start)
        return wall to TimeSource(wallMillis = { wall.millis.get() })
    }

    @Test
    fun wallRollbackCannotRewriteCoveredTimeOrStrandTheTick() {
        val (wall, source) = wallClock(march)
        val home = directory.resolve("rollback")
        val state = RuntimeState.initialize(home, march, false, source)
        state.zones.register(west())
        publish(state, "check", "55 1 10 3 *")

        // A forward wall sample opens the window at the sampled minute.
        wall.millis.set(march + 30 * 60_000)
        val advanced = state.sweep.step(state.now(), 16, 2)
        assertEquals(march + 30 * 60_000, advanced.window?.asOf)
        assertTrue(advanced.window?.complete == true)

        // The wall clock rolls back behind already-covered time. A read-only
        // sample must not report a lower instant, and a planner tick must not
        // try to reopen a window that is already behind the durable floor.
        wall.millis.set(march - 60 * 60_000)
        assertTrue(state.now() >= march + 30 * 60_000, "logical now moved backward after rollback")
        val afterRollback = state.sweep.step(state.now(), 16, 2)
        assertNull(afterRollback.window, "tick reopened covered time after a rollback")
        assertEquals(advanced.coveredUntil, afterRollback.coveredUntil)
    }

    @Test
    fun restartBehindRecordedFrontierStillSamplesForward() {
        val (_, source) = wallClock(march)
        val home = directory.resolve("restart")
        val state = RuntimeState.initialize(home, march, false, source)
        state.zones.register(west())
        publish(state, "check", "55 1 10 3 *")
        val floor = state.journal.write { it.sampleClamped(march + 60 * 60_000) }
        assertEquals(march + 60 * 60_000, floor)
        // A fresh process opens the same directory while its wall clock is far
        // behind the frontier already committed by the previous run.
        val (late, lateSource) = wallClock(march - 24 * 60 * 60_000)
        late.millis.set(march - 24 * 60 * 60_000)
        val reopened = RuntimeState.open(home, lateSource)
        assertEquals(floor, reopened.now(), "reopened logical clock dropped behind the durable floor")
        // Sampling again persists the same floor; the wall hint cannot pull it back.
        assertEquals(floor, reopened.journal.write { it.sampleClamped(reopened.time.wallMillis()) })
        assertEquals(floor, reopened.journal.read { it.clockFloor() })
    }

    @Test
    fun logicalAdvanceDoesNotShortenMonotonicWaits() {
        val monotonic = AtomicLong(5_000_000_000L)
        val source = TimeSource(wallMillis = { march }, monotonicNanos = { monotonic.get() })
        val state = RuntimeState.initialize(directory.resolve("monotonic"), march, true, source)
        val before = state.clock.monotonicNanos()

        // Jump the logical clock far forward: manual advance only touches the
        // durable floor and must leave the monotonic scale untouched.
        state.advance(march + 7 * 24 * 60 * 60_000)
        assertEquals(before, state.clock.monotonicNanos())
        monotonic.addAndGet(2_000_000_000L)
        assertEquals(before + 2_000_000_000L, state.clock.monotonicNanos())
    }

    @Test
    fun committedEffectKeepsItsRealUtcAcrossLogicalAdvance() {
        val (wall, source) = wallClock(march + 1234)
        val state = dueWorkClock(directory.resolve("effect"), source)
        val work = state.claims.acquire("worker", 5000)!!
        val real = march + 1234
        val action = ExecuteAction(state.claims, state.effects, actualNow = { wall.millis.get() })
        val effect = (action.run(work.claim.key, work.claim.token) as ExecuteResult.Committed).effect
        assertEquals(real, effect.firedAt)
        val completion = state.claims.complete(work.claim.key, work.claim.token, WorkOutcome.Reported(effect.receiptId))
        assertEquals(Completion.FIRED, completion.state)
        assertEquals(real, completion.receipt?.effect?.firedAt)

        // Push logical time days past the effect and rebuild the ledger view. The
        // historical receipt must keep the exact UTC it committed, not the later
        // logical instant.
        state.advance(march + 9 * 24 * 60 * 60_000)
        val stored = state.journal.read { it.receipt(work.claim.key) }!!
        assertEquals(real, stored.effect.firedAt)
        assertEquals(real, state.effects.find(work.claim.key)!!.firedAt)
    }

    @Test
    fun processTimeoutFollowsMonotonicScaleNotLogicalTime() {
        // The worker timeout is measured on the monotonic scale. Use a fake child
        // that only exits after the fake monotonic clock passes the limit, while
        // wall/logical time stands still; the worker must still time out on the
        // monotonic budget rather than hanging or being shortened by logical time.
        val monotonic = AtomicLong(0)
        val source = TimeSource(wallMillis = { march }, monotonicNanos = { monotonic.get() })
        val state = dueWorkClock(directory.resolve("timeout"), source)
        val child = FakeChild(monotonic)
        val worker = Worker(
            state.home,
            state.claims,
            launch = { _, _, _ -> child },
            monotonicNanos = source.monotonicNanos,
        )
        val result = worker.once(WorkerOptions("timeout-worker", leaseMillis = 2_000, timeoutMillis = 1_000))!!
        assertTrue(result.process.outcome is WorkOutcome.Uncertain)
        assertEquals("worker-timeout", (result.process.outcome as WorkOutcome.Uncertain).reason)
        assertTrue(child.killed, "timed-out child was not destroyed")
        assertTrue(result.process.runtimeMillis >= 1_000, "timeout fired before its monotonic budget")
    }

    private fun dueWorkClock(home: Path, source: TimeSource): RuntimeState {
        val state = RuntimeState.initialize(home, march, true, source)
        state.zones.register(west())
        publish(state, "check", "55 1 10 3 *")
        val result = state.sweep.step(state.now(), 16, 2)
        require(result.appended == 1 && result.window?.complete == true)
        return state
    }

    /**
     * A child process that never exits on its own. Its [waitFor] advances the fake
     * monotonic clock so the worker observes a monotonic timeout budget even
     * though wall and logical time never move.
     */
    private class FakeChild(private val monotonic: AtomicLong) : Process() {
        @Volatile var killed = false

        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()
        override fun getInputStream(): InputStream = ByteArrayInputStream(ByteArray(0))
        override fun getErrorStream(): InputStream = ByteArrayInputStream(ByteArray(0))

        override fun waitFor(): Int {
            while (!killed) {
                monotonic.addAndGet(50_000_000L) // 50 ms per poll
                Thread.sleep(1)
            }
            return 137
        }

        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
            val budget = AtomicLong(TimeUnit.MILLISECONDS.toNanos(unit.toMillis(timeout)))
            while (!killed) {
                monotonic.addAndGet(50_000_000L)
                Thread.sleep(1)
                budget.addAndGet(-50_000_000L)
                if (budget.get() <= 0) {
                    return false
                }
            }
            return true
        }

        override fun exitValue(): Int = 137
        override fun isAlive(): Boolean = !killed
        override fun destroy() {
            killed = true
        }

        override fun destroyForcibly(): Process {
            killed = true
            return this
        }
    }
}
