package clockharbor.service

import clockharbor.calendar.CivilTime
import clockharbor.calendar.isDigest
import clockharbor.journal.*
import clockharbor.planner.OccurrenceKey
import com.google.gson.JsonObject
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

private const val ARCHIVE = "clockharbor-receipts-v1"
private const val RECORD_LIMIT = 32 * 1024
private const val PAGE_SIZE = 256

data class ReceiptArchiveReport(val through: Long, val rows: Long, val sha256: String) {
    fun toRecord(): JsonObject =
        record("format" to ARCHIVE, "through" to through, "rows" to rows, "sha256" to sha256)
}

class ReceiptArchive {
    fun write(state: RuntimeState, file: Path): ReceiptArchiveReport {
        val target = file.toAbsolutePath().normalize()
        require(!target.startsWith(state.home.toAbsolutePath().normalize())) {
            "receipt archive cannot replace a file in the state directory"
        }
        val directory = target.parent
        val stage = Files.createTempFile(directory, ".receipts-", ".jsonl")
        try {
            val report = Files.newBufferedWriter(stage, Charsets.UTF_8).use { writer ->
                writeArchive(state) { line ->
                    require(line.length <= RECORD_LIMIT) { "receipt archive line exceeds its bound" }
                    writer.write(line)
                    writer.write("\n")
                }
            }
            syncFile(stage)
            Files.move(stage, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            syncFolder(directory)
            return report
        } finally {
            Files.deleteIfExists(stage)
        }
    }

    private fun writeArchive(state: RuntimeState, output: (String) -> Unit): ReceiptArchiveReport {
        val first = state.observations.receiptPage(0, null, PAGE_SIZE)
        val through = first.integer("through")
        val checksum = LinesDigest()
        fun emit(value: JsonObject) {
            val line = value.toString()
            output(line)
            checksum.include(line)
        }

        emit(record("format" to ARCHIVE, "through" to through))
        var current = first
        var count = 0L
        while (true) {
            for (element in current.array("rows")) {
                val row = element.objectValue()
                count++
                check(row.integer("observed") == count) { "receipt sequence jumped during archive write" }
                emit(record("receipt" to row))
            }
            if (!current.bool("more")) {
                break
            }
            current = state.observations.receiptPage(current.integer("next"), through, PAGE_SIZE)
        }
        check(count == through) { "receipt archive omitted committed observations" }
        val report = ReceiptArchiveReport(through, count, checksum.finish())
        output(record("footer" to true, "rows" to count, "sha256" to report.sha256).toString())
        return report
    }

    fun check(path: Path): ReceiptArchiveReport = StrictLines(path, RECORD_LIMIT).use { readArchive(it::next) }

    private fun readArchive(input: () -> String?): ReceiptArchiveReport {
        val checksum = LinesDigest()
        val first = requireNotNull(input()) { "empty receipt archive" }
        val header = V1Json.objectText(first).fields(setOf("format", "through"))
        require(header.string("format") == ARCHIVE) { "unsupported receipt archive" }
        val through = header.integer("through")
        require(through >= 0) { "negative archive high-water mark" }
        checksum.include(first)
        var count = 0L
        while (true) {
            val line = requireNotNull(input()) { "missing receipt archive footer" }
            val item = V1Json.objectText(line)
            if (item.has("footer")) {
                item.fields(setOf("footer", "rows", "sha256"))
                require(item.bool("footer") && item.integer("rows") == count &&
                    item.string("sha256") == checksum.finish() && through == count
                ) { "receipt archive checksum or count mismatch" }
                require(input() == null) { "unexpected content after receipt archive footer" }
                return ReceiptArchiveReport(through, count, item.string("sha256"))
            }
            val row = item.fields(setOf("receipt")).obj("receipt")
            count++
            require(count <= through && row.integer("observed") == count) { "receipt archive sequence mismatch" }
            verifyReceipt(row)
            checksum.include(line)
        }
    }

    private fun verifyReceipt(row: JsonObject) {
        val key = OccurrenceKey.parse(row.string("key"))
        require(isDigest(row.string("receiptId")) && isDigest(row.string("actionSha256"))) { "invalid receipt archive identity" }
        val receipt = Effects.receiptID(key, row.string("actionSha256"))
        require(row.string("receiptId") == receipt) { "receipt does not correspond to its action and occurrence" }
        require(row.int("fold") == key.fold && row.string("nominalLocal") == key.nominal) {
            "receipt archive local identity disagrees with key"
        }
        CivilTime.instant(row.string("firedAtUtc"))
        CivilTime.instant(row.string("recordedAtLogicalUtc"))
        CivilTime.minute(row.string("dueUtc"))
    }
}
