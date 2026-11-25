package clockharbor.service

import clockharbor.calendar.ActionSpec
import clockharbor.calendar.CivilTime
import clockharbor.calendar.Cron
import clockharbor.calendar.FoldPolicy
import clockharbor.calendar.GapPolicy
import clockharbor.calendar.Lateness
import clockharbor.calendar.LatenessMode
import clockharbor.calendar.MINUTE_MILLIS
import clockharbor.calendar.RetryPolicy
import clockharbor.calendar.RevisionDraft
import clockharbor.journal.*
import clockharbor.planner.OccurrenceState
import clockharbor.zones.ZoneSnapshot
import com.google.gson.JsonObject
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import kotlin.random.Random

internal class Benchmark(
    private val home: Path,
    private val plans: Int,
    private val rows: Int,
    private val emit: (JsonObject) -> Unit,
) {
    fun run() {
        require(!Files.exists(home)) { "benchmark state directory already exists" }
        sparseCalendar()
        val prepared = materialization()
        acquisition(prepared)
    }

    private fun sparseCalendar() {
        val seed = 2111
        val generate = Random(seed)
        val start = LocalDate.of(2028, 1, 1)
        val end = start.plusDays(90)
        val input = List(plans) {
            SparseSpec(generate.nextInt(1, 32), generate.nextInt(1, 5), generate.nextInt(0, 24), generate.nextInt(0, 60))
        }
        val compiled = input.map { Cron.compile("${it.minute} ${it.hour} ${it.day} ${it.month} *") }
        val expected = input.sumOf { item ->
            (0 until ChronoUnit.DAYS.between(start, end)).count { offset ->
                val day = start.plusDays(offset)
                day.dayOfMonth == item.day && day.monthValue == item.month
            }
        }
        var counted = 0
        val time = measure {
            counted = compiled.sumOf { it.between(start.atStartOfDay(), end.atStartOfDay()).count() }
        }
        check(counted == expected) { "calendar enumeration disagrees with daily reference" }
        emit(record(
            "benchmark" to "sparse-cron", "plans" to plans, "seed" to seed, "days" to 90,
            "matches" to counted, "oracle" to expected, "elapsedNanos" to time,
        ))
    }

    private fun materialization(): ReadyData {
        val start = CivilTime.minute("2028-01-01T00:00:00Z")
        val asOf = start + (rows - 1) * MINUTE_MILLIS
        val retained = minOf(rows, 1000)
        val runtime = RuntimeState.initialize(home, start, true)
        val zone = ZoneSnapshot("Fixture/UTC", "bench", start, asOf + 2 * MINUTE_MILLIS, 0, emptyList())
        runtime.zones.register(zone)
        val revision = RevisionDraft(
            "short", 0, start, Cron.compile("* * * * *"), zone.zoneId, zone.version, zone.sha256, GapPolicy.SKIP,
            FoldPolicy.EARLY, Lateness(LatenessMode.MAX_AGE, (retained - 1) * MINUTE_MILLIS),
            ActionSpec("record", "benchmark", "row"), RetryPolicy(2, 100),
        )
        runtime.publish.submit(revision, start)
        runtime.advance(asOf)
        var pages = 0
        var inserted = 0
        var peakPage = 0
        var observedHeap = 0L
        val elapsed = measure {
            do {
                val progress = runtime.sweep.step(asOf, 512, 1)
                pages += progress.pages
                inserted += progress.appended
                peakPage = maxOf(peakPage, progress.appended)
                observedHeap = maxOf(observedHeap, usedHeap())
            } while (progress.pendingWindow)
        }
        val counts = runtime.journal.read { it.stateCounts() }
        check(inserted == rows && counts[OccurrenceState.READY] == retained.toLong()) { "materialized set differs from reference" }
        check((counts[OccurrenceState.SKIPPED_LATE] ?: 0) == (rows - retained).toLong())
        emit(record(
            "benchmark" to "durable-window-pages", "rows" to inserted, "pages" to pages, "peakRowsPerPage" to peakPage,
            "ready" to retained, "late" to (rows - retained), "sampledHeapBytes" to observedHeap, "elapsedNanos" to elapsed,
        ))
        return ReadyData(runtime, asOf, start + (rows - retained) * MINUTE_MILLIS)
    }

    private fun acquisition(data: ReadyData) {
        val lookups = 2000
        val referenceRuns = 25
        var primary = 0L
        var fullScan = 0L
        val plan = data.runtime.journal.read { tx ->
            val query = """
                SELECT due FROM occurrences
                WHERE state='READY' AND due<=? AND (retry_at IS NULL OR retry_at<=?)
                ORDER BY due,schedule,revision,nominal,fold LIMIT 1
            """.trimIndent()
            primary = measure {
                repeat(lookups) {
                    check(tx.nextReady(data.asOf)?.due == data.earliest)
                }
            }
            val sequential = query.replace("FROM occurrences", "FROM occurrences NOT INDEXED")
            fullScan = measure {
                repeat(referenceRuns) {
                    val found = tx.db.one(sequential, data.asOf, data.asOf) { getLong(1) }
                    check(found == data.earliest) { "indexed ready result disagrees with full scan" }
                }
            }
            tx.db.query("EXPLAIN QUERY PLAN $query", data.asOf, data.asOf) {
                com.google.gson.JsonPrimitive(getString("detail"))
            }
        }
        emit(record(
            "benchmark" to "ready-selection-index", "rows" to rows,
            "indexedRuns" to lookups, "indexedMeanNanos" to primary / lookups,
            "fullScanRuns" to referenceRuns, "fullScanMeanNanos" to fullScan / referenceRuns,
            "earliest" to V1Json.utc(data.earliest), "queryPlan" to records(plan),
        ))
    }

    private data class SparseSpec(val day: Int, val month: Int, val hour: Int, val minute: Int)
    private data class ReadyData(val runtime: RuntimeState, val asOf: Long, val earliest: Long)

    private fun measure(block: () -> Unit): Long {
        val start = System.nanoTime()
        block()
        return System.nanoTime() - start
    }

    private fun usedHeap(): Long {
        val process = Runtime.getRuntime()
        return process.totalMemory() - process.freeMemory()
    }
}
