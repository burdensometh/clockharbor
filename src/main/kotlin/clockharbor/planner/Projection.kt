package clockharbor.planner

import clockharbor.calendar.BacklogMerge
import clockharbor.calendar.CivilTime
import clockharbor.calendar.RevisionSlice
import clockharbor.zones.Decision
import clockharbor.zones.SnapshotCatalog
import clockharbor.zones.ZoneBinding
import clockharbor.zones.ZoneKey
import clockharbor.zones.ZoneResolver
import java.util.PriorityQueue

class Projection(private val catalog: SnapshotCatalog) {
    fun ordered(
        slices: List<RevisionSlice>,
        asOf: Long,
        windowId: Long?,
        after: SortKey?,
    ): Sequence<Occurrence> = sequence {
        val queue = PriorityQueue<StreamHead>(compareBy { it.head.order })
        val resolvers = HashMap<ZoneBinding, ZoneResolver>()
        val artifacts = HashMap<ZoneBinding, clockharbor.zones.ZoneSnapshot>()
        for (slice in slices) {
            if (after != null && slice.until <= after.anchor) {
                continue
            }
            val draft = slice.revision.draft
            val binding = ZoneBinding(ZoneKey(draft.zoneId, draft.zoneVersion), draft.zoneSha256)
            val artifact = artifacts.getOrPut(binding) { catalog.load(binding) }
            val resolver = resolvers.getOrPut(binding) { ZoneResolver(artifact) }
            artifact.requireCoverage(slice.from, slice.until)
            val iterator = sliceRows(slice, resolver, asOf, windowId, after).iterator()
            if (iterator.hasNext()) {
                queue.add(StreamHead(iterator.next(), iterator))
            }
        }
        while (queue.isNotEmpty()) {
            val current = queue.remove()
            yield(current.head)
            if (current.rest.hasNext()) {
                queue.add(StreamHead(current.rest.next(), current.rest))
            }
        }
    }

    private fun sliceRows(
        slice: RevisionSlice,
        resolver: ZoneResolver,
        asOf: Long,
        windowId: Long?,
        after: SortKey?,
    ): Sequence<Occurrence> = sequence {
        val begin = maxOf(slice.from, after?.anchor ?: slice.from)
        val localStart = CivilTime.local(begin + resolver.minimumOffsetMillis)
        val localUntil = CivilTime.local(slice.until + resolver.maximumOffsetMillis)
        val revision = slice.revision
        val draft = revision.draft
        // Runnable backlog strictly older than the frozen as-of minute of a durable window is
        // held for the backlog merge when the revision opts in; the on-time minute stays READY.
        val mergeBacklog = windowId != null && draft.backlogMerge == BacklogMerge.LATEST
        val reference = CivilTime.floorMinute(asOf)
        val heap = PriorityQueue<Occurrence>(compareBy { it.order })

        for (nominal in draft.cron.between(localStart, localUntil)) {
            val earliest = CivilTime.millis(nominal) - resolver.maximumOffsetMillis
            while (heap.isNotEmpty() && heap.peek().anchor < earliest) {
                yield(heap.remove())
            }
            for (resolution in resolver.resolve(nominal, draft.gapPolicy, draft.foldPolicy)) {
                if (resolution.anchor !in begin until slice.until) {
                    continue
                }
                val key = OccurrenceKey(revision.scheduleId, revision.number, CivilTime.format(nominal), resolution.ordinal)
                if (after != null && SortKey(resolution.anchor, key) <= after) {
                    continue
                }
                val due = resolution.due
                val state = when {
                    resolution.policy == Decision.GAP_SKIP -> OccurrenceState.SKIPPED_GAP
                    due != null && draft.lateness.expired(due, asOf) -> OccurrenceState.SKIPPED_LATE
                    mergeBacklog && resolution.anchor < reference -> OccurrenceState.HELD
                    else -> OccurrenceState.READY
                }
                heap.add(
                    Occurrence(
                        key, resolution.anchor, due, resolution.offsetMinutes, resolution.policy,
                        windowId, asOf, revision.actionSha256, state,
                    ),
                )
            }
        }
        while (heap.isNotEmpty()) {
            yield(heap.remove())
        }
    }

    private data class StreamHead(val head: Occurrence, val rest: Iterator<Occurrence>)
}
