package clockharbor.journal

import clockharbor.planner.OccurrenceState

data class AuditReport(
    val publication: Long,
    val totalWindows: Long,
    val activeWindow: Long?,
    val coveredUntil: Long,
    val currentClock: Long,
    val states: Map<OccurrenceState, Long>,
    val totalAttempts: Long,
    val observedReceipts: Long,
    val effectRecords: Long,
    val pendingEffects: Long,
    val drainEpoch: Long,
    val drainClosed: Boolean,
)

fun Journal.audit(effects: Effects): AuditReport {
    require(home.toAbsolutePath().normalize() == effects.home.toAbsolutePath().normalize()) {
        "audit requires the two ledgers from one state directory"
    }
    return exclusive { main ->
        effects.exclusive { ledger ->
            ChronicleAudit.verify(main, ledger)
            val tx = PlanTx(main)
            val state = tx.drainState()
            val count = count(ledger, "effects")
            val witnessed = count(main, "receipts")
            AuditReport(
                tx.publication(), count(main, "windows"), tx.activeWindow()?.id, tx.coveredUntil(), tx.clockFloor(),
                tx.stateCounts(), count(main, "attempts"), witnessed, count, count - witnessed,
                state.epoch, state.closed,
            )
        }
    }
}

private fun count(db: java.sql.Connection, table: String): Long =
    checkNotNull(db.one("SELECT count(*) FROM $table") { getLong(1) })
