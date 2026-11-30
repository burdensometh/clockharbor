package clockharbor.service

import clockharbor.claims.Claims
import clockharbor.claims.Drain
import clockharbor.executor.ExecuteAction
import clockharbor.executor.Worker
import clockharbor.journal.Effects
import clockharbor.journal.Journal
import clockharbor.journal.LogicalClock
import clockharbor.journal.TimeSource
import clockharbor.planner.PlanWindow
import clockharbor.planner.Preview
import clockharbor.planner.Projection
import clockharbor.planner.Publish
import clockharbor.planner.Sweep
import clockharbor.planner.Trace
import clockharbor.planner.SeedPublisher
import clockharbor.zones.SnapshotCatalog
import java.nio.file.Path

class RuntimeState private constructor(
    val home: Path,
    val journal: Journal,
    val effects: Effects,
    val manual: Boolean,
    val time: TimeSource,
    plannerAfterPage: (PlanWindow) -> Unit,
    drainAfterBarrier: (Long) -> Unit,
) {
    /**
     * Service tick, claim retries and drain reports all read the same durable
     * logical clock through this object. Its floor never moves backward; the
     * monotonic scale it exposes stays independent so advancing logical time
     * cannot shorten a wait or a process timeout.
     */
    val clock = LogicalClock(journal, manual, time)
    val zones = SnapshotCatalog(journal)
    private val projection = Projection(zones)
    val publish = Publish(journal)
    val seed = SeedPublisher(journal)
    val preview = Preview(journal, projection)
    val trace = Trace(journal, zones)
    val sweep = Sweep(journal, clock, projection, plannerAfterPage)
    val claims = Claims(journal, effects, clock)
    val drain = Drain(journal, claims, clock, drainAfterBarrier)
    val observations = Observations(journal)
    val operations = OperationalView(journal)

    fun now(): Long = clock.now()

    fun advance(value: Long): Long {
        check(manual) { "advancing logical clock requires manual mode" }
        return journal.write {
            require(value >= it.clockFloor()) { "manual clock cannot move backward" }
            it.sample(value)
        }
    }

    fun worker(afterProcess: (clockharbor.executor.ProcessObservation) -> Unit = {}): Worker =
        Worker(home, claims, monotonicNanos = clock::monotonicNanos, afterProcess = afterProcess)

    fun executor(fault: clockharbor.executor.ChildFault): ExecuteAction {
        return ExecuteAction(
            claims, effects,
            actualNow = time.wallMillis,
            beforeEffect = {
                if (fault == clockharbor.executor.ChildFault.BEFORE_EFFECT) {
                    Runtime.getRuntime().halt(66)
                }
            },
            afterEffect = {
                if (fault == clockharbor.executor.ChildFault.AFTER_EFFECT) {
                    Runtime.getRuntime().halt(74)
                }
            },
        )
    }

    companion object {
        fun initialize(home: Path, start: Long, manual: Boolean, time: TimeSource = TimeSource.SYSTEM): RuntimeState {
            val journal = Journal(home)
            journal.initialize(start, manual)
            val effects = Effects(home)
            effects.initialize()
            return RuntimeState(home, journal, effects, manual, time, {}, {})
        }

        fun open(
            home: Path,
            time: TimeSource = TimeSource.SYSTEM,
            afterPage: (PlanWindow) -> Unit = {},
            afterBarrier: (Long) -> Unit = {},
        ): RuntimeState {
            val journal = Journal(home)
            journal.open()
            val effects = Effects(home)
            effects.open()
            return RuntimeState(home, journal, effects, journal.read { it.manual() }, time, afterPage, afterBarrier)
        }
    }
}
