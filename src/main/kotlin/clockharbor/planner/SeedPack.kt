package clockharbor.planner

import clockharbor.calendar.Revision
import clockharbor.calendar.RevisionDraft
import clockharbor.journal.*
import clockharbor.zones.ZoneBinding
import clockharbor.zones.ZoneKey
import clockharbor.zones.ZoneSnapshot

class SeedPack(zones: List<ZoneSnapshot>, drafts: List<RevisionDraft>) {
    val zones: List<ZoneSnapshot> = java.util.List.copyOf(zones)
    val drafts: List<RevisionDraft> = java.util.List.copyOf(drafts)

    init {
        require(this.zones.size <= 64 && this.drafts.size <= 512 && this.zones.size + this.drafts.size > 0) {
            "seed pack requires content and at most 64 zones and 512 revisions"
        }
        val zoneKeys = HashSet<ZoneKey>()
        for (zone in this.zones) {
            require(zoneKeys.add(ZoneKey(zone.zoneId, zone.version))) { "seed pack repeats a zone binding" }
        }
        val prior = HashMap<String, RevisionDraft>()
        for (draft in this.drafts) {
            val previous = prior.put(draft.scheduleId, draft)
            if (previous != null) {
                require(draft.expectedRevision == previous.expectedRevision + 1 && draft.effectiveAt > previous.effectiveAt) {
                    "seed revisions for ${draft.scheduleId} are not in consecutive activation order"
                }
            }
        }
    }
}

data class SeedReport(
    val before: Long,
    val after: Long,
    val logical: Long,
    val installed: List<ZoneBinding>,
    val reused: List<ZoneBinding>,
    val revisions: List<Revision>,
)

class SeedPublisher(private val journal: Journal) {
    fun install(pack: SeedPack, expectedPublication: Long, now: Long): SeedReport {
        require(expectedPublication >= 0) { "expected publication must be nonnegative" }
        return journal.write { tx ->
            val before = tx.publication()
            check(before == expectedPublication) { "seed publication conflict: expected $expectedPublication, have $before" }
            // Validate every action contract in the batch before any zone or
            // revision is committed. One unsupported version rejects the whole
            // batch, so no legal neighbour activates and no zone is installed.
            pack.drafts.forEach { it.action.requireSupportedContract() }
            val logical = tx.sample(now)
            val installed = ArrayList<ZoneBinding>()
            val reused = ArrayList<ZoneBinding>()
            for (zone in pack.zones) {
                val key = ZoneKey(zone.zoneId, zone.version)
                val binding = ZoneBinding(key, zone.sha256)
                if (tx.insertZone(zone)) {
                    installed += binding
                } else {
                    val old = checkNotNull(tx.loadZone(key))
                    require(old.sha256 == binding.sha256) { "seed pack conflicts with existing zone ${key.zoneId}/${key.version}" }
                    reused += binding
                }
            }
            val revisions = pack.drafts.map { publishBound(tx, it, logical) }
            val after = tx.publication()
            check(after - before == revisions.size.toLong()) { "seed publication count diverged" }
            SeedReport(before, after, logical, installed, reused, revisions)
        }
    }
}
