package clockharbor.service

import clockharbor.calendar.CivilTime
import clockharbor.journal.V1Json
import clockharbor.journal.record
import clockharbor.journal.records
import clockharbor.zones.TzdbImport
import com.google.gson.JsonObject

internal object ZoneCommands {
    fun available(args: List<String>): JsonObject {
        val options = Arguments(args, setOf("zone"))
        val zone = options.required("zone")
        val provider = TzdbImport()
        return record(
            "zoneId" to zone,
            "versions" to records(provider.versions(zone).map {
                record("providerVersion" to it.providerVersion, "artifactVersion" to it.artifactVersion)
            }),
        )
    }

    fun freeze(args: List<String>): JsonObject {
        val options = Arguments(args, setOf("zone", "version", "from", "until"))
        val frozen = TzdbImport().freeze(
            options.required("zone"), options.required("version"),
            CivilTime.minute(options.required("from")), CivilTime.minute(options.required("until")),
        )
        return V1Json.zone(frozen)
    }
}
