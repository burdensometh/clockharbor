package clockharbor.service

import clockharbor.journal.AuditReport
import clockharbor.journal.V1Json
import clockharbor.journal.record
import clockharbor.planner.OccurrenceState
import com.google.gson.JsonObject

internal fun auditRecord(report: AuditReport): JsonObject {
    return record(
        "format" to "clockharbor-audit-v1",
        "verified" to true,
        "publication" to report.publication,
        "windows" to report.totalWindows,
        "partialWindow" to report.activeWindow,
        "coveredUntil" to V1Json.utc(report.coveredUntil),
        "logicalUtc" to V1Json.utc(report.currentClock),
        "occurrences" to record(*OccurrenceState.entries.map { state ->
            state.name to (report.states[state] ?: 0)
        }.toTypedArray()),
        "attempts" to report.totalAttempts,
        "observedReceipts" to report.observedReceipts,
        "effectRecords" to report.effectRecords,
        "pendingEffects" to report.pendingEffects,
        "drain" to record("epoch" to report.drainEpoch, "closed" to report.drainClosed),
    )
}
