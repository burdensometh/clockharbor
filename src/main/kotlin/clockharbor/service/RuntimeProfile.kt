package clockharbor.service

import clockharbor.calendar.CivilTime
import clockharbor.executor.WorkerOptions
import clockharbor.journal.V1Json
import clockharbor.journal.bool
import clockharbor.journal.fields
import clockharbor.journal.int
import clockharbor.journal.integer
import clockharbor.journal.obj
import clockharbor.journal.record
import clockharbor.journal.string
import com.google.gson.JsonObject
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.Path

data class RuntimeProfile(
    val manual: Boolean = false,
    val initialAt: Long? = null,
    val port: Int = 32870,
    val tickMillis: Long = 1000,
    val pageSize: Int = 128,
    val tickPages: Int = 8,
    val leaseMillis: Long = 10_000,
    val timeoutMillis: Long = 30_000,
    val idleMillis: Long = 0,
) {
    init {
        require(manual == (initialAt != null)) { "manual profile requires an initial UTC timestamp" }
        if (initialAt != null) {
            require(initialAt in CivilTime.firstInstant.toEpochMilli() until CivilTime.endInstant.toEpochMilli()) {
                "profile initial UTC time is outside the scheduling domain"
            }
        }
        require(port in 0..65535) { "profile port is out of range" }
        require(tickMillis in 25..60_000) { "profile tickMillis must be 25–60000" }
        require(pageSize in 1..512 && tickPages in 1..128) { "profile page sizes are out of range" }
        require(idleMillis in 0..300_000) { "profile idleMillis must be 0–300000" }
        WorkerOptions("profile-check", leaseMillis, timeoutMillis)
    }

    fun checkMode(manualState: Boolean) {
        require(manual == manualState) { "profile clock mode differs from durable state" }
    }

    fun toRecord(): JsonObject {
        return record(
            "format" to "clockharbor-profile-v1",
            "clock" to record("manual" to manual, "initialUtc" to initialAt?.let(V1Json::utc)),
            "planner" to record("port" to port, "tickMillis" to tickMillis, "pageSize" to pageSize, "tickPages" to tickPages),
            "worker" to record("leaseMillis" to leaseMillis, "timeoutMillis" to timeoutMillis, "idleMillis" to idleMillis),
        )
    }

    companion object {
        fun load(path: Path): RuntimeProfile {
            return decode(V1Json.objectText(readText(path, 32 * 1024)))
        }

        fun decode(value: JsonObject): RuntimeProfile {
            value.fields(setOf("format", "clock", "planner", "worker"))
            require(value.string("format") == "clockharbor-profile-v1") { "unsupported service profile format" }
            val clock = value.obj("clock").fields(setOf("manual", "initialUtc"))
            val planner = value.obj("planner").fields(setOf("port", "tickMillis", "pageSize", "tickPages"))
            val worker = value.obj("worker").fields(setOf("leaseMillis", "timeoutMillis", "idleMillis"))
            val initialTime = when {
                clock.get("initialUtc").isJsonNull -> null
                else -> CivilTime.instant(clock.string("initialUtc")).toEpochMilli()
            }
            return RuntimeProfile(
                clock.bool("manual"), initialTime, planner.int("port"), planner.integer("tickMillis"),
                planner.int("pageSize"), planner.int("tickPages"), worker.integer("leaseMillis"),
                worker.integer("timeoutMillis"), worker.integer("idleMillis"),
            )
        }
    }
}

internal fun readText(path: Path, cap: Int): String {
    val bytes = Files.newInputStream(path).use { it.readNBytes(cap + 1) }
    require(bytes.size <= cap) { "JSON document exceeds $cap bytes" }
    val decoder = Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
    return decoder.decode(ByteBuffer.wrap(bytes)).toString()
}
