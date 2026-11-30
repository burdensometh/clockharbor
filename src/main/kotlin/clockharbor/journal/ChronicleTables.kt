package clockharbor.journal

internal enum class ColumnType { TEXT, INTEGER }

internal data class DumpColumn(val name: String, val type: ColumnType, val optional: Boolean = false)

internal data class DumpTable(
    val name: String,
    val columns: List<DumpColumn>,
    val order: String,
    val effect: Boolean = false,
) {
    val columnNames = columns.map { it.name }.toSet()
    private val namesSql = columns.joinToString(",") { it.name }
    val select = "SELECT $namesSql FROM $name ORDER BY $order"
    val insert = "INSERT INTO $name($namesSql) VALUES(${columns.joinToString(",") { "?" }})"
}

private fun columns(description: String): List<DumpColumn> = description.split(' ').map { item ->
    val (name, type) = item.split(':')
    val value = when (type.first()) {
        's' -> ColumnType.TEXT
        'i' -> ColumnType.INTEGER
        else -> error("invalid expected column kind")
    }
    DumpColumn(name, value, type.endsWith("?"))
}

internal val dumpTables = listOf(
    DumpTable(
        "meta",
        columns("singleton:i covered_until:i clock_floor:i publication:i drain_epoch:i drain_closed:i"),
        "singleton",
    ),
    DumpTable("clock_mode", columns("singleton:i manual:i"), "singleton"),
    DumpTable("zones", columns("zone_id:s version:s digest:s payload:s"), "zone_id,version"),
    DumpTable(
        "revisions",
        columns("schedule:s number:i effective:i publication:i zone_id:s zone_version:s zone_digest:s action_digest:s payload:s"),
        "publication",
    ),
    DumpTable(
        "windows",
        columns("id:i from_utc:i until_utc:i as_of:i cutoff:i cursor_anchor:i? cursor_key:s? rows_count:i complete:i"),
        "id",
    ),
    DumpTable(
        "occurrences",
        columns(
            "occurrence_key:s schedule:s revision:i nominal:s fold:i anchor:i due:i? offset_minutes:i? " +
                "decision:s window_id:i as_of:i action_digest:s state:s attempts:i retry_at:i? failure:s?",
        ),
        "anchor,schedule,revision,nominal,fold",
    ),
    DumpTable(
        "attempts",
        columns("occurrence_key:s attempt:i worker:s token:s acquired:i lease_until:i epoch:i closed:s?"),
        "occurrence_key,attempt",
    ),
    DumpTable(
        "receipts",
        columns("observed:i occurrence_key:s receipt_id:s action_digest:s fired_at:i recorded_at:i subject:s result_text:s"),
        "observed",
    ),
    DumpTable("drain_requests", columns("request_id:s epoch:i requested_at:i"), "request_id"),
    DumpTable("plan_drains", columns("schedule:s epoch:i closed:i"), "schedule"),
    DumpTable(
        "plan_drain_requests",
        columns("schedule:s request_id:s epoch:i requested_at:i"),
        "schedule,request_id",
    ),
    DumpTable("events", columns("sequence:i logical_at:i kind:s schedule:s? occurrence_key:s? details:s"), "sequence"),
    DumpTable(
        "effects",
        columns("occurrence_key:s receipt_id:s action_digest:s fired_at:i subject:s effect_text:s"),
        "occurrence_key",
        effect = true,
    ),
)
