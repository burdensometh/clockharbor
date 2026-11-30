package clockharbor.journal

import clockharbor.calendar.CivilTime
import com.google.gson.JsonObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.nio.channels.FileChannel
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.sql.Connection
import java.sql.ResultSet
import java.util.HexFormat

private const val CHRONICLE = "chronicle-v1"
private const val MAX_LINE = 256 * 1024
private const val MAX_ROWS = 2_000_000L

data class ChronicleReport(val rows: Long, val sha256: String)

class V1Codec {
    fun export(journal: Journal, effects: Effects, destination: Path): ChronicleReport {
        val target = destination.toAbsolutePath().normalize()
        check(!target.startsWith(journal.home.toAbsolutePath().normalize())) { "export path must be outside the live state directory" }
        val parent = target.parent
        val stage = Files.createTempFile(parent, ".chronicle-", ".jsonl")
        try {
            val report = Files.newBufferedWriter(stage, UTF_8).use { out ->
                journal.exclusive { main ->
                    effects.exclusive { ledger ->
                        writeConsistent(main, ledger, out)
                    }
                }
            }
            syncFile(stage)
            Files.move(stage, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            syncFolder(parent)
            return report
        } finally {
            Files.deleteIfExists(stage)
        }
    }

    fun restore(source: Path, destination: Path, beforePublish: () -> Unit = {}): ChronicleReport {
        val target = destination.toAbsolutePath().normalize()
        require(!Files.exists(target)) { "restore destination already exists" }
        Files.createDirectories(target.parent)
        val stage = Files.createTempDirectory(target.parent, ".restore-")
        try {
            val journal = Journal(stage)
            val effects = Effects(stage)
            journal.initialize(CivilTime.firstInstant.toEpochMilli(), false)
            effects.initialize()
            val report = StrictLines(source).use { input ->
                journal.exclusive { main ->
                    effects.exclusive { ledger ->
                        main.update("DELETE FROM clock_mode")
                        main.update("DELETE FROM meta")
                        val result = readConsistent(main, ledger, input)
                        ChronicleAudit.verify(main, ledger)
                        // Restored state is canonical: legacy embedded zone rules become v2 artifacts
                        // before the staged directory can be published.
                        PlanTx(main).migrateZoneArtifacts()
                        result
                    }
                }
            }
            beforePublish()
            require(!Files.exists(target)) { "restore destination appeared during validation" }
            syncFile(stage.resolve("journal.sqlite"))
            syncFile(stage.resolve("effects.sqlite"))
            syncFolder(stage)
            Files.move(stage, target, StandardCopyOption.ATOMIC_MOVE)
            syncFolder(target.parent)
            return report
        } finally {
            if (Files.exists(stage)) {
                Files.walk(stage).use { paths ->
                    paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
                }
            }
        }
    }

    private fun writeConsistent(main: Connection, ledger: Connection, out: BufferedWriter): ChronicleReport {
        val digest = LinesDigest()
        val header = record("format" to CHRONICLE, "version" to 1).toString()
        writeLine(out, header)
        digest.include(header)
        var rows = 0L
        for (table in dumpTables) {
            val db = if (table.effect) ledger else main
            db.createStatement().use { statement ->
                statement.executeQuery(table.select).use { result ->
                    while (result.next()) {
                        check(rows < MAX_ROWS) { "chronicle exceeds row limit" }
                        val text = record("table" to table.name, "row" to dumpRow(table, result)).toString()
                        writeLine(out, text)
                        digest.include(text)
                        rows++
                    }
                }
            }
        }
        val report = ChronicleReport(rows, digest.finish())
        writeLine(out, record("footer" to true, "rows" to rows, "sha256" to report.sha256).toString())
        return report
    }

    private fun readConsistent(main: Connection, ledger: Connection, input: StrictLines): ChronicleReport {
        val headerLine = requireNotNull(input.next()) { "missing chronicle header" }
        val header = V1Json.objectText(headerLine).fields(setOf("format", "version"))
        require(header.string("format") == CHRONICLE && header.int("version") == 1) { "unsupported chronicle format" }
        val digest = LinesDigest()
        digest.include(headerLine)
        val indexes = dumpTables.withIndex().associate { (index, table) -> table.name to index }
        val zoneBindings = HashMap<String, String>()
        var at = 0
        var rows = 0L
        while (true) {
            val line = requireNotNull(input.next()) { "chronicle ended before its footer" }
            val envelope = V1Json.objectText(line)
            if (envelope.has("footer")) {
                envelope.fields(setOf("footer", "rows", "sha256"))
                require(envelope.bool("footer") && envelope.integer("rows") == rows) { "chronicle row count mismatch" }
                val hash = digest.finish()
                require(envelope.string("sha256") == hash) { "chronicle digest mismatch" }
                require(input.next() == null) { "unexpected chronicle content after footer" }
                return ChronicleReport(rows, hash)
            }
            envelope.fields(setOf("table", "row"))
            val tableIndex = indexes[envelope.string("table")] ?: error("unknown chronicle table")
            require(tableIndex >= at && rows < MAX_ROWS) { "chronicle row order or budget invalid" }
            at = tableIndex
            val table = dumpTables[tableIndex]
            val db = if (table.effect) ledger else main
            val row = envelope.obj("row")
            if (table.name == "zones") {
                row.fields(table.columnNames)
                val key = "${row.string("zone_id")}/${row.string("version")}"
                val previous = zoneBindings.put(key, row.string("digest"))
                require(previous == null || previous == row.string("digest")) {
                    "chronicle binds zone version $key to two digests"
                }
            }
            check(db.update(table.insert, *readRow(table, row)) == 1)
            digest.include(line)
            rows++
        }
    }

    private fun dumpRow(table: DumpTable, row: ResultSet): JsonObject {
        val fields = table.columns.map { column ->
            val value: Any? = when (column.type) {
                ColumnType.TEXT -> row.getString(column.name)
                ColumnType.INTEGER -> row.optionalLong(column.name)
            }
            column.name to value
        }
        return record(*fields.toTypedArray())
    }

    private fun readRow(table: DumpTable, row: JsonObject): Array<Any?> {
        row.fields(table.columnNames)
        return table.columns.map { column ->
            if (row.get(column.name).isJsonNull) {
                require(column.optional) { "${table.name}.${column.name} cannot be null" }
                null
            } else {
                when (column.type) {
                    ColumnType.TEXT -> row.string(column.name)
                    ColumnType.INTEGER -> row.integer(column.name)
                }
            }
        }.toTypedArray()
    }

    private fun writeLine(out: BufferedWriter, text: String) {
        require(text.length <= MAX_LINE) { "chronicle record exceeds line limit" }
        out.write(text)
        out.write("\n")
    }
}

internal class LinesDigest {
    private val digest = MessageDigest.getInstance("SHA-256")

    fun include(line: String) {
        digest.update(line.toByteArray(UTF_8))
        digest.update(10.toByte())
    }

    fun finish(): String = HexFormat.of().formatHex(digest.digest())
}

internal class StrictLines(path: Path, private val limit: Int = MAX_LINE) : AutoCloseable {
    private val input = BufferedReader(
        InputStreamReader(
            Files.newInputStream(path),
            UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT),
        ),
    )

    fun next(): String? {
        val line = StringBuilder()
        while (true) {
            val current = input.read()
            when (current) {
                -1 -> {
                    require(line.isEmpty()) { "chronicle final record must end with LF" }
                    return null
                }
                10 -> return line.toString()
                13 -> throw IllegalArgumentException("chronicle records must use LF without CR")
                else -> {
                    require(line.length < limit) { "archive record exceeds line limit" }
                    line.append(current.toChar())
                }
            }
        }
    }

    override fun close() = input.close()
}

internal fun syncFile(path: Path) = FileChannel.open(path, StandardOpenOption.WRITE).use { it.force(true) }
internal fun syncFolder(path: Path) = FileChannel.open(path, StandardOpenOption.READ).use { it.force(true) }
