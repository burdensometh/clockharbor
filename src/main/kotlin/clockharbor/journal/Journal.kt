package clockharbor.journal

import clockharbor.calendar.CivilTime
import clockharbor.zones.SnapshotRepository
import clockharbor.zones.ZoneBinding
import clockharbor.zones.ZoneKey
import clockharbor.zones.ZoneSnapshot
import java.nio.file.Path
import java.sql.Connection
import java.sql.ResultSet

class Journal(val home: Path) : SnapshotRepository {
    private val sqlite = Sqlite(home.resolve("journal.sqlite"), JOURNAL_ID, journalSchema)

    fun initialize(start: Long, manual: Boolean) {
        requireRuntimeClock(start)
        sqlite.initialize()
        sqlite.write { db ->
            db.update(
                "INSERT INTO meta VALUES(1,?,?,0,0,0) ON CONFLICT(singleton) DO NOTHING",
                CivilTime.floorMinute(start), start,
            )
            db.update("INSERT INTO clock_mode VALUES(1,?) ON CONFLICT(singleton) DO NOTHING", manual)
            check(PlanTx(db).manual() == manual) { "state directory was initialized with a different clock mode" }
            PlanTx(db).migrateZoneArtifacts()
        }
    }

    fun open() {
        check(java.nio.file.Files.isRegularFile(home.resolve("journal.sqlite"))) { "journal does not exist at $home" }
        sqlite.initialize()
        if (read { it.hasLegacyZoneArtifacts() }) {
            sqlite.write { db -> PlanTx(db).migrateZoneArtifacts() }
        }
        read { tx ->
            tx.coveredUntil()
            tx.manual()
        }
    }

    fun <T> read(action: (PlanTx) -> T): T = sqlite.read { action(PlanTx(it)) }
    fun <T> write(action: (PlanTx) -> T): T = sqlite.write { action(PlanTx(it)) }

    internal fun <T> exclusive(action: (Connection) -> T): T = sqlite.write(action)

    override fun storedZone(key: ZoneKey): ZoneSnapshot? = read { it.loadZone(key) }

    override fun insertZone(snapshot: ZoneSnapshot): Boolean {
        return write { tx -> tx.insertZone(snapshot) }
    }

    override fun zoneBindings(): List<ZoneBinding> = read { tx ->
        tx.db.query("SELECT zone_id,version,digest FROM zones ORDER BY zone_id,version") {
            ZoneBinding(ZoneKey(getString(1), getString(2)), getString(3))
        }
    }
}

class PlanTx internal constructor(internal val db: Connection) {
    fun sample(raw: Long): Long {
        requireRuntimeClock(raw)
        db.update("UPDATE meta SET clock_floor=max(clock_floor,?) WHERE singleton=1", raw)
        return clockFloor()
    }

    fun clockFloor(): Long = metaLong("clock_floor")
    fun coveredUntil(): Long = metaLong("covered_until")
    fun publication(): Long = metaLong("publication")

    private fun metaLong(column: String): Long {
        return checkNotNull(db.one("SELECT $column FROM meta WHERE singleton=1") { getLong(1) }) {
            "uninitialized journal"
        }
    }

    fun manual(): Boolean =
        checkNotNull(db.one("SELECT manual FROM clock_mode WHERE singleton=1") { getBoolean(1) }) {
            "uninitialized clock mode"
        }

    fun loadZone(key: ZoneKey): ZoneSnapshot? {
        return db.one("SELECT * FROM zones WHERE zone_id=? AND version=?", key.zoneId, key.version, read = ::zoneRow)
    }
}

fun PlanTx.insertZone(snapshot: ZoneSnapshot): Boolean {
    return db.update(
        "INSERT INTO zones VALUES(?,?,?,?) ON CONFLICT(zone_id,version) DO NOTHING",
        snapshot.zoneId, snapshot.version, snapshot.sha256, V1Json.zone(snapshot).toString(),
    ) == 1
}

internal fun requireRuntimeClock(value: Long) {
    require(value in CivilTime.firstInstant.toEpochMilli() until CivilTime.endInstant.toEpochMilli()) {
        "logical clock is outside the scheduling domain"
    }
}

internal fun zoneRow(row: ResultSet): ZoneSnapshot {
    val snapshot = V1Json.readZone(V1Json.objectText(row.getString("payload")))
    check(
        snapshot.zoneId == row.getString("zone_id") &&
            snapshot.version == row.getString("version") &&
            snapshot.sha256 == row.getString("digest"),
    ) { "zone payload differs from stored binding" }
    return snapshot
}
