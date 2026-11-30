package clockharbor.planner

import clockharbor.calendar.CivilTime
import clockharbor.calendar.RevisionSlice
import clockharbor.journal.*

data class SweepProgress(
    val window: PlanWindow?,
    val pages: Int,
    val appended: Int,
    val coveredUntil: Long,
    val pendingWindow: Boolean,
)

class Sweep(
    private val journal: Journal,
    private val clock: LogicalClock,
    private val projection: Projection,
    private val afterPage: (PlanWindow) -> Unit = {},
) {
    private var active: Reading? = null

    @Synchronized
    fun step(now: Long, pageSize: Int, budget: Int): SweepProgress {
        require(pageSize in 1..512 && budget in 1..128) { "planner page size or budget out of bounds" }
        var appended = 0
        var latest: PlanWindow? = null
        var pages = 0
        repeat(budget) {
            val window = journal.write { tx -> tx.openWindow(clock, now) }
                ?: return status(latest, pages, appended)
            val reading = cursor(window)
            val items = ArrayList<Occurrence>(pageSize)
            while (items.size < pageSize && reading.items.hasNext()) {
                items += reading.items.next()
            }
            val complete = !reading.items.hasNext()
            val updated = try {
                journal.write { tx -> tx.commitPage(window, items, complete) }
            } catch (exception: Exception) {
                active = null
                throw exception
            }
            pages++
            appended += items.size
            latest = updated
            reading.window = updated
            if (complete) {
                active = null
            }
            afterPage(updated)
            if (complete) {
                return status(latest, pages, appended)
            }
        }
        return status(latest, pages, appended)
    }

    private fun status(last: PlanWindow?, pages: Int, appended: Int): SweepProgress {
        return journal.read { tx -> SweepProgress(last, pages, appended, tx.coveredUntil(), tx.activeWindow() != null) }
    }

    private fun cursor(window: PlanWindow): Reading {
        val cached = active
        if (cached != null && cached.window == window) {
            return cached
        }
        val slices = journal.read { tx -> tx.revisionSlices(window.from, window.until, window.cutoff) }
        val items = projection.ordered(slices, window.asOf, window.id, window.cursor).iterator()
        return Reading(window, items).also { active = it }
    }

    private data class Reading(var window: PlanWindow, val items: Iterator<Occurrence>)
}

data class PreviewPage(
    val from: Long,
    val until: Long,
    val publication: Long,
    val rows: List<Occurrence>,
    val more: Boolean,
    val cursor: SortKey?,
)

class Preview(private val journal: Journal, private val projection: Projection) {
    fun run(schedule: String, from: Long, until: Long, limit: Int, after: SortKey?, publication: Long? = null): PreviewPage {
        require(from < until && CivilTime.isMinute(from) && CivilTime.isMinute(until)) { "invalid preview interval" }
        require(until - from <= 366 * clockharbor.calendar.DAY_MILLIS) { "preview interval exceeds 366 days" }
        require(limit in 1..1000) { "invalid preview limit" }
        require(after == null || after.occurrence.scheduleId == schedule && after.anchor in from until until) {
            "preview cursor does not belong to the requested range"
        }
        val (view, slices) = journal.read { tx ->
            val latest = tx.publication()
            val snapshot = publication ?: latest
            require(snapshot in 0..latest) { "preview publication is beyond durable history" }
            val revisions = tx.revisions(schedule)
            check(revisions.firstOrNull()?.publication?.let { it <= snapshot } == true) {
                "unknown schedule at preview publication: $schedule"
            }
            snapshot to tx.revisionSlices(from, until, snapshot, schedule)
        }
        return collect(from, until, view, slices, limit, after)
    }

    private fun collect(
        from: Long,
        until: Long,
        view: Long,
        slices: List<RevisionSlice>,
        limit: Int,
        after: SortKey?,
    ): PreviewPage {
        val iterator = projection.ordered(slices, from, null, after).iterator()
        val rows = ArrayList<Occurrence>(limit)
        while (rows.size < limit && iterator.hasNext()) {
            rows += iterator.next()
        }
        return PreviewPage(from, until, view, rows, iterator.hasNext(), rows.lastOrNull()?.order)
    }
}
