package clockharbor.service

import clockharbor.journal.*
import com.google.gson.JsonObject

class OperationalView(private val journal: Journal) {
    fun dispatch(schedule: String?): JsonObject {
        return journal.read { tx ->
            if (schedule != null) {
                require(tx.latestRevision(schedule) != null) { "unknown schedule $schedule" }
            }
            val lag = tx.planningLag()
            val dispatch = tx.dispatchSummary(schedule)
            val gate = tx.drainState()
            val planGate = schedule?.let { tx.planDrainState(it) }
            val planBlocked = if (planGate?.closed == true && !gate.closed) dispatch.readyNow else 0
            record(
                "schedule" to schedule,
                "asOf" to V1Json.utc(tx.clockFloor()),
                "planner" to record(
                    "coveredUntil" to V1Json.utc(lag.observedThrough),
                    "expectedUntil" to V1Json.utc(lag.expectedWindowUntil),
                    "uncoveredMinutes" to lag.missingMinutes,
                    "committedInOpenWindow" to lag.activeWindowRows,
                    "windowAsOf" to lag.activeWindowAsOf?.let(V1Json::utc),
                ),
                "dispatch" to record(
                    "ready" to dispatch.readyNow,
                    "readyButDrainClosed" to if (gate.closed) dispatch.readyNow else 0,
                    "readyButPlanDrainClosed" to planBlocked,
                    "waitingForRetry" to dispatch.waitingOnRetry,
                    "scheduledLater" to dispatch.scheduledLater,
                    "firstReadyKey" to dispatch.firstReady?.external(),
                    "nextRetryUtc" to dispatch.nextRetry?.let(V1Json::utc),
                    "nextDueUtc" to dispatch.nextDue?.let(V1Json::utc),
                    "owned" to dispatch.owned,
                    "expired" to dispatch.expired,
                    "oldestLeaseUntil" to dispatch.oldestActiveLeaseUntil?.let(V1Json::utc),
                ),
                "drain" to drainState(gate),
                "planDrain" to planGate?.takeIf { it.closed }?.let(::planDrainState),
            )
        }
    }

    fun window(id: Long): JsonObject {
        return journal.read { tx ->
            val counts = requireNotNull(tx.windowInspection(id)) { "unknown window $id" }
            record(
                "window" to counts.id,
                "observedAsOf" to V1Json.utc(tx.clockFloor()),
                "byState" to records(counts.outcomes.map {
                    record(
                        "state" to it.state,
                        "count" to it.count,
                        "firstAnchorUtc" to V1Json.utc(it.firstAnchor),
                        "lastAnchorUtc" to V1Json.utc(it.lastAnchor),
                    )
                }),
            )
        }
    }
}
