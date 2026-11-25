package clockharbor.zones

import clockharbor.calendar.CivilTime
import clockharbor.calendar.MINUTE_MILLIS
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.zone.ZoneRules
import java.time.zone.ZoneRulesProvider

data class TzdbVersion(val providerVersion: String, val artifactVersion: String)

class TzdbImport {
    fun versions(zoneId: String): List<TzdbVersion> {
        val available = ZoneRulesProvider.getVersions(checkedZoneId(zoneId))
        require(available.isNotEmpty()) { "the runtime has no rules for $zoneId" }
        return available.keys.map { TzdbVersion(it, alias(it)) }
    }

    fun freeze(zoneId: String, providerVersion: String, from: Long, until: Long): ZoneSnapshot {
        val canonical = checkedZoneId(zoneId)
        val rules = ZoneRulesProvider.getVersions(canonical)[providerVersion]
            ?: throw IllegalArgumentException("the installed runtime does not provide $canonical/$providerVersion")
        require(from < until && CivilTime.isMinute(from) && CivilTime.isMinute(until)) {
            "time zone export needs a nonempty minute-aligned UTC range"
        }
        return freezeRules(canonical, providerVersion, rules, from, until)
    }

    private fun freezeRules(zoneId: String, version: String, rules: ZoneRules, from: Long, until: Long): ZoneSnapshot {
        val begin = Instant.ofEpochMilli(from)
        val end = Instant.ofEpochMilli(until)
        val initial = toMinutes(rules.getOffset(begin))
        val changes = ArrayList<Transition>()
        var previous = begin
        while (true) {
            val transition = rules.nextTransition(previous) ?: break
            val at = transition.instant
            if (at >= end) {
                break
            }
            check(at > previous) { "timezone provider did not advance transition cursor" }
            require(at.nano == 0 && at.toEpochMilli() % MINUTE_MILLIS == 0L) {
                "v1 supports only minute-aligned timezone transitions: $zoneId at $at"
            }
            require(changes.size < 512) { "timezone export exceeds 512 transitions" }
            val prior = if (changes.isEmpty()) initial else changes.last().offsetMinutes
            check(toMinutes(transition.offsetBefore) == prior) { "timezone provider returned a discontinuous transition list" }
            changes.add(Transition(at.toEpochMilli(), toMinutes(transition.offsetAfter)))
            previous = at
        }
        return ZoneSnapshot(zoneId, alias(version), from, until, initial, changes)
    }

    private fun checkedZoneId(input: String): String {
        require(input in ZoneId.getAvailableZoneIds()) { "unknown JDK timezone ID: $input" }
        return input
    }

    private fun alias(version: String): String {
        require(version.isNotEmpty() && version.length <= 50 && version.all { it.isLetterOrDigit() && it.code < 128 || it in "_-" }) {
            "unexpected rule-provider version"
        }
        return "tzdb-$version"
    }

    private fun toMinutes(offset: ZoneOffset): Int {
        require(offset.totalSeconds % 60 == 0) { "v1 cannot express a sub-minute UTC offset" }
        return offset.totalSeconds / 60
    }
}
