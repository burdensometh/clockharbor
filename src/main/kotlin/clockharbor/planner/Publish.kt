package clockharbor.planner

import clockharbor.calendar.CivilTime
import clockharbor.calendar.Revision
import clockharbor.calendar.RevisionDraft
import clockharbor.journal.*
import clockharbor.zones.ZoneKey

class Publish(private val journal: Journal) {
    fun submit(draft: RevisionDraft, sampledNow: Long): Revision {
        return journal.write { tx -> publishBound(tx, draft, tx.sample(sampledNow)) }
    }
}

internal fun publishBound(tx: PlanTx, draft: RevisionDraft, logical: Long): Revision {
    // Reject an unsupported controlled-action contract before touching any
    // durable state, so a rejected revision cannot activate or advance the
    // publication counter.
    draft.action.requireSupportedContract()
    val artifact = requireNotNull(tx.loadZone(ZoneKey(draft.zoneId, draft.zoneVersion))) {
        "missing zone ${draft.zoneId}/${draft.zoneVersion}"
    }
    require(artifact.sha256 == draft.zoneSha256) { "content does not match requested zone binding" }
    require(artifact.covers(draft.effectiveAt)) { "activation is outside the bound zone snapshot" }
    val prior = tx.latestRevision(draft.scheduleId)
    val previous = prior?.number ?: 0
    check(previous == draft.expectedRevision) { "revision conflict: expected ${draft.expectedRevision}, have $previous" }
    if (prior != null) {
        require(draft.effectiveAt > prior.effectiveAt) { "activation must follow the prior revision" }
    }
    val publishedFloor = maxOf(tx.coveredUntil(), tx.activeWindow()?.until ?: Long.MIN_VALUE)
    val earliest = maxOf(CivilTime.ceilMinute(logical), publishedFloor)
    require(draft.effectiveAt >= earliest) { "activation would modify already-covered or elapsed time" }
    return tx.insertRevision(draft, previous + 1)
}
