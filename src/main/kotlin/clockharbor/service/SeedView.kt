package clockharbor.service

import clockharbor.journal.*
import clockharbor.planner.SeedPack
import clockharbor.planner.SeedReport
import clockharbor.zones.ZoneBinding
import com.google.gson.JsonObject

internal data class SeedRequest(val pack: SeedPack, val expected: Long)

internal object SeedView {
    fun decode(root: JsonObject): SeedRequest {
        root.fields(setOf("format", "expectedPublication", "zones", "revisions"))
        require(root.string("format") == "clockharbor-seed-v1") { "unsupported seed format" }
        val zones = root.array("zones")
        val revisions = root.array("revisions")
        require(zones.size() <= 64 && revisions.size() <= 512) { "seed pack exceeds its row limits" }
        return SeedRequest(
            SeedPack(zones.map { V1Json.readZone(it.objectValue()) }, revisions.map { V1Json.readDraft(it.objectValue()) }),
            root.integer("expectedPublication"),
        )
    }

    fun encode(request: SeedRequest): JsonObject {
        return record(
            "format" to "clockharbor-seed-v1",
            "expectedPublication" to request.expected,
            "zones" to records(request.pack.zones.map(V1Json::zone)),
            "revisions" to records(request.pack.drafts.map(V1Json::draft)),
        )
    }

    fun report(result: SeedReport): JsonObject {
        return record(
            "before" to result.before,
            "after" to result.after,
            "logicalUtc" to V1Json.utc(result.logical),
            "installedZones" to records(result.installed.map(::binding)),
            "reusedZones" to records(result.reused.map(::binding)),
            "revisions" to records(result.revisions.map(V1Json::revision)),
        )
    }

    private fun binding(value: ZoneBinding): JsonObject =
        record("zoneId" to value.key.zoneId, "version" to value.key.version, "sha256" to value.sha256)
}
