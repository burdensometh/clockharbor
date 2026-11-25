package clockharbor.executor

import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

data class WorkerLoopOptions(
    val worker: WorkerOptions,
    val tasks: Int,
    val idleMillis: Long,
    val pollMillis: Long = 250,
    val continuous: Boolean = false,
) {
    init {
        require(tasks in 1..100_000) { "task budget must be 1–100000" }
        require(idleMillis in 0..300_000) { "idle budget is outside its bounds" }
        require(pollMillis in 25..2000) { "worker polling cap must be 25–2000 ms" }
    }
}

data class DispatchHint(val nextLogicalMillis: Long?, val now: Long, val manual: Boolean, val onDrain: Boolean)

data class WorkerTotals(
    val attempted: Int,
    val idlePolls: Long,
    val stoppedBy: String,
)

class WorkerLoop(
    private val worker: Worker,
    private val hint: () -> DispatchHint?,
    private val monotonicNanos: () -> Long = System::nanoTime,
    private val waitMillis: (Long) -> Unit = Thread::sleep,
) {
    private val requested = AtomicBoolean()

    fun stop() {
        requested.set(true)
    }

    fun run(options: WorkerLoopOptions, emit: (WorkerResult) -> Unit): WorkerTotals {
        var processed = 0
        var idlePolls = 0L
        var idleSince = monotonicNanos()
        while (!requested.get()) {
            val result = worker.once(options.worker)
            if (result != null) {
                emit(result)
                processed++
                if (!options.continuous && processed >= options.tasks) {
                    return WorkerTotals(processed, idlePolls, "task-budget")
                }
                idleSince = monotonicNanos()
                continue
            }

            idlePolls++
            val age = TimeUnit.NANOSECONDS.toMillis(monotonicNanos() - idleSince)
            if (!options.continuous && age >= options.idleMillis) {
                return WorkerTotals(processed, idlePolls, "idle")
            }
            val remainder = if (options.continuous) options.pollMillis else options.idleMillis - age
            val suggested = waitDuration(hint(), options.pollMillis)
            waitMillis(minOf(suggested, remainder).coerceAtLeast(1))
        }
        return WorkerTotals(processed, idlePolls, "shutdown")
    }

    private fun waitDuration(view: DispatchHint?, poll: Long): Long {
        val due = view?.nextLogicalMillis ?: return poll
        if (view.manual || view.onDrain) {
            return poll
        }
        // Another worker can complete or publish a newer head during sleep.
        // A bounded poll also handles process-local wall clock adjustments.
        return (due - view.now).coerceIn(25, poll)
    }
}
