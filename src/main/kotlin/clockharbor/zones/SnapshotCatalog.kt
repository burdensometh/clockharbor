package clockharbor.zones

import clockharbor.calendar.isDigest

data class ZoneKey(val zoneId: String, val version: String)

data class ZoneBinding(val key: ZoneKey, val sha256: String) {
    init {
        require(isDigest(sha256)) { "invalid zone binding digest" }
    }
}

interface SnapshotRepository {
    fun storedZone(key: ZoneKey): ZoneSnapshot?
    fun insertZone(snapshot: ZoneSnapshot): Boolean
    fun zoneBindings(): List<ZoneBinding>
}

class SnapshotCatalog(private val repository: SnapshotRepository) {
    fun register(snapshot: ZoneSnapshot): ZoneBinding {
        val key = ZoneKey(snapshot.zoneId, snapshot.version)
        if (!repository.insertZone(snapshot)) {
            val old = checkNotNull(repository.storedZone(key))
            require(snapshot.sha256 == old.sha256) {
                "zone version is already bound to another digest: ${key.zoneId}/${key.version}"
            }
        }
        return ZoneBinding(key, snapshot.sha256)
    }

    fun load(binding: ZoneBinding): ZoneSnapshot {
        val artifact = repository.storedZone(binding.key)
            ?: throw IllegalArgumentException("missing zone ${binding.key.zoneId}/${binding.key.version}")
        check(artifact.sha256 == binding.sha256) { "stored zone digest does not match the bound revision" }
        return artifact
    }

    fun bindings(): List<ZoneBinding> = repository.zoneBindings()

    /**
     * Loads every bound artifact and re-verifies both digests. A v2 artifact can be checked
     * without any journal history because the rules digest is derived from canonical rules text.
     */
    fun artifacts(): List<Pair<ZoneBinding, ZoneArtifact>> = bindings().map { binding ->
        binding to ZoneArtifact.of(load(binding))
    }
}
