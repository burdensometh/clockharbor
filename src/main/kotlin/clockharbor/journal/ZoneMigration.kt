package clockharbor.journal

import clockharbor.zones.ZoneArtifactFormat
import java.sql.ResultSet

/**
 * Rewrites stored `clockharbor-zone-v1` payloads as canonical `clockharbor-zone-v2` artifacts.
 *
 * Only the payload column changes. The `digest` column, every revision foreign key and every
 * occurrence stay untouched, so old occurrences, retained local labels and previews keep the
 * exact binding they were published with. The migration is idempotent, verified against the
 * stored binding before any row is written, and runs inside the caller's transaction so an
 * interrupted open leaves the previous payloads in place.
 */
fun PlanTx.migrateZoneArtifacts() {
    val rows = db.query("SELECT * FROM zones ORDER BY zone_id,version", read = ::zoneRowForMigration)
    for (row in rows) {
        val encoded = V1Json.objectText(row.payload)
        val snapshot = V1Json.readZone(encoded)
        check(snapshot.zoneId == row.zoneId && snapshot.version == row.version && snapshot.sha256 == row.digest) {
            "zone payload differs from stored binding: ${row.zoneId}/${row.version}"
        }
        when (ZoneArtifactFormat.of(encoded.string("format"))) {
            ZoneArtifactFormat.V2 -> Unit
            ZoneArtifactFormat.V1 -> {
                val upgraded = V1Json.zone(snapshot).toString()
                check(upgraded.length <= 256 * 1024) { "zone artifact exceeds its bound" }
                check(
                    db.update(
                        "UPDATE zones SET payload=? WHERE zone_id=? AND version=? AND digest=?",
                        upgraded, row.zoneId, row.version, row.digest,
                    ) == 1,
                )
            }
        }
    }
}

fun PlanTx.hasLegacyZoneArtifacts(): Boolean {
    return checkNotNull(db.one("SELECT count(*) FROM zones WHERE payload LIKE ?", "%\"$LEGACY_FORMAT\"%") { getLong(1) }) > 0
}

private const val LEGACY_FORMAT = "clockharbor-zone-v1"

private data class MigratingZoneRow(val zoneId: String, val version: String, val digest: String, val payload: String)

private fun zoneRowForMigration(row: ResultSet): MigratingZoneRow =
    MigratingZoneRow(row.getString("zone_id"), row.getString("version"), row.getString("digest"), row.getString("payload"))
