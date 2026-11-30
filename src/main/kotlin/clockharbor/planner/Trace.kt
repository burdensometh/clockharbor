package clockharbor.planner

import clockharbor.calendar.CivilTime
import clockharbor.calendar.FoldPolicy
import clockharbor.calendar.Revision
import clockharbor.calendar.checkedId
import clockharbor.journal.Journal
import clockharbor.journal.revisions
import clockharbor.zones.Decision
import clockharbor.zones.Resolution
import clockharbor.zones.SnapshotCatalog
import clockharbor.zones.ZoneBinding
import clockharbor.zones.ZoneKey
import clockharbor.zones.ZoneResolver
import java.time.LocalDateTime

enum class ProjectionNotice {
    CRON_EXCLUDED,
    OUTSIDE_ZONE,
    FOLD_FILTERED,
    OUTSIDE_REVISION,
    GAP_OMITTED,
    WOULD_FIRE,
}

data class NominalDecision(
    val occurrence: OccurrenceKey?,
    val resolution: Resolution?,
    val notice: ProjectionNotice,
    val sources: Set<clockharbor.calendar.OccurrenceSource> = emptySet(),
)

data class RevisionTrace(
    val revision: Revision,
    val until: Long?,
    val candidates: List<NominalDecision>,
)

data class NominalTrace(
    val schedule: String,
    val label: String,
    val publication: Long,
    val choices: List<RevisionTrace>,
)

class Trace(private val journal: Journal, private val catalog: SnapshotCatalog) {
    fun explain(schedule: String, local: String, publication: Long?): NominalTrace {
        checkedId(schedule, "schedule")
        val label = CivilTime.label(local)
        val (view, revisions) = journal.read { tx ->
            val head = tx.publication()
            val selected = publication ?: head
            require(selected in 0..head) { "trace publication is beyond durable history" }
            val revisions = tx.revisions(schedule).filter { it.publication <= selected }
            require(revisions.isNotEmpty()) { "schedule is absent at publication $selected" }
            require(revisions.size <= 512) { "trace spans more than 512 published revisions" }
            selected to revisions
        }
        val cache = HashMap<ZoneBinding, ZoneResolver>()
        val choices = revisions.mapIndexed { index, revision ->
            val end = revisions.getOrNull(index + 1)?.effectiveAt
            RevisionTrace(revision, end, decisions(revision, end, label, cache))
        }
        return NominalTrace(schedule, CivilTime.format(label), view, choices)
    }

    private fun decisions(
        revision: Revision,
        end: Long?,
        label: LocalDateTime,
        resolvers: MutableMap<ZoneBinding, ZoneResolver>,
    ): List<NominalDecision> {
        val draft = revision.draft
        val sources = draft.sources(label)
        if (sources.isEmpty()) {
            return listOf(NominalDecision(null, null, ProjectionNotice.CRON_EXCLUDED))
        }
        val key = ZoneKey(draft.zoneId, draft.zoneVersion)
        val binding = ZoneBinding(key, draft.zoneSha256)
        val resolver = resolvers.getOrPut(binding) { ZoneResolver(catalog.load(binding)) }
        val candidates = resolver.resolve(label, draft.gapPolicy, FoldPolicy.BOTH)
        if (candidates.isEmpty()) {
            return listOf(NominalDecision(null, null, ProjectionNotice.OUTSIDE_ZONE, sources))
        }
        return candidates.map { candidate ->
            val occurrence = OccurrenceKey(revision.scheduleId, revision.number, CivilTime.format(label), candidate.ordinal)
            val notice = when {
                !permitsFold(draft.foldPolicy, candidate.policy) -> ProjectionNotice.FOLD_FILTERED
                candidate.anchor < revision.effectiveAt || end != null && candidate.anchor >= end -> ProjectionNotice.OUTSIDE_REVISION
                candidate.due == null -> ProjectionNotice.GAP_OMITTED
                else -> ProjectionNotice.WOULD_FIRE
            }
            NominalDecision(occurrence, candidate, notice, sources)
        }
    }

    private fun permitsFold(policy: FoldPolicy, resolution: Decision): Boolean {
        return when (resolution) {
            Decision.FOLD_EARLY -> policy != FoldPolicy.LATE
            Decision.FOLD_LATE -> policy != FoldPolicy.EARLY
            else -> true
        }
    }
}
