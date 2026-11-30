package clockharbor.journal

import clockharbor.calendar.RevisionSlice
import clockharbor.planner.Occurrence
import clockharbor.planner.PlanWindow
import clockharbor.planner.Projection
import clockharbor.zones.SnapshotCatalog
import clockharbor.zones.SnapshotRepository
import clockharbor.zones.ZoneBinding
import clockharbor.zones.ZoneKey
import clockharbor.zones.ZoneSnapshot
import java.sql.Connection

internal class PlanClosure(zones: Map<ZoneKey, ZoneSnapshot>) {
    private val projection = Projection(SnapshotCatalog(ArchivedZones(zones)))

    fun verify(tx: PlanTx, windows: Collection<PlanWindow>) {
        for (window in windows) {
            if (window.rows == 0L && !window.complete) {
                // A window may have failed coverage before its first page.
                continue
            }
            val slices = tx.revisionSlices(window.from, window.until, window.cutoff)
            verifyWindow(tx.db, window, slices)
        }
    }

    private fun verifyWindow(main: Connection, window: PlanWindow, slices: List<RevisionSlice>) {
        val queue = projection.ordered(slices, window.asOf, window.id, null).iterator()
        val sql = """
            SELECT * FROM occurrences WHERE window_id=?
            ORDER BY anchor,schedule,revision,nominal,fold
        """
        main.prepareStatement(sql).use { statement ->
            statement.setLong(1, window.id)
            statement.executeQuery().use { result ->
                var seen = 0L
                while (result.next()) {
                    check(queue.hasNext()) { "window ${window.id} contains unexpected occurrence rows" }
                    val archived = occurrenceRow(result)
                    val planned = queue.next()
                    check(equalProjection(archived, planned)) {
                        "window ${window.id} expected ${planned.key.external()}, archived ${archived.key.external()}"
                    }
                    seen++
                }
                check(seen == window.rows) { "window ${window.id} row count changed during audit" }
            }
        }
        if (window.complete) {
            check(!queue.hasNext()) { "window ${window.id} is complete with omitted occurrences" }
        }
    }

    private fun equalProjection(a: Occurrence, b: Occurrence): Boolean {
        return a.key == b.key && a.anchor == b.anchor && a.due == b.due && a.offsetMinutes == b.offsetMinutes &&
            a.decision == b.decision && a.window == b.window && a.asOf == b.asOf && a.actionSha256 == b.actionSha256 &&
            a.sources == b.sources
    }

    private class ArchivedZones(private val zones: Map<ZoneKey, ZoneSnapshot>) : SnapshotRepository {
        override fun storedZone(key: ZoneKey): ZoneSnapshot? = zones[key]

        override fun insertZone(snapshot: ZoneSnapshot): Boolean =
            error("a chronicle audit cannot mutate its zone view")

        override fun zoneBindings(): List<ZoneBinding> =
            zones.map { (key, snapshot) -> ZoneBinding(key, snapshot.sha256) }
    }
}
