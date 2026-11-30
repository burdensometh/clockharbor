package clockharbor

import clockharbor.calendar.*
import clockharbor.journal.*
import clockharbor.service.RuntimeState
import clockharbor.zones.ZoneSnapshot
import java.nio.file.Path

internal val march = stamp("2024-03-10T06:55:00Z")

internal fun initialized(home: Path, start: Long = march): RuntimeState {
    val runtime = RuntimeState.initialize(home, start, true)
    runtime.zones.register(west())
    return runtime
}

internal fun publish(
    runtime: RuntimeState,
    name: String,
    expression: String,
    effective: Long = march,
    gap: GapPolicy = GapPolicy.SKIP,
    fold: FoldPolicy = FoldPolicy.BOTH,
    age: Long? = null,
    attempts: Int = 3,
    zone: ZoneSnapshot = west(),
    expected: Int = 0,
    explicit: List<String> = emptyList(),
) {
    runtime.publish.submit(
        RevisionDraft(
            name, expected, effective, Cron.compile(expression), zone.zoneId, zone.version, zone.sha256, gap, fold,
            age?.let { Lateness(LatenessMode.MAX_AGE, it) } ?: Lateness(LatenessMode.ALL),
            ActionSpec("record", name, "clock fixture"), RetryPolicy(attempts, 1000),
            explicit.map(CivilTime::label),
        ),
        runtime.now(),
    )
}

internal fun dueWork(home: Path, schedules: List<String> = listOf("check"), attempts: Int = 3): RuntimeState {
    val state = initialized(home)
    for (schedule in schedules) {
        publish(state, schedule, "55 1 10 3 *", attempts = attempts)
    }
    val result = state.sweep.step(state.now(), 16, 2)
    require(result.appended == schedules.size && result.window?.complete == true)
    return state
}
