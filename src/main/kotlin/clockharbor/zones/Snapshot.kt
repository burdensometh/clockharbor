package clockharbor.zones

import clockharbor.calendar.CivilTime
import clockharbor.calendar.DAY_MILLIS
import clockharbor.calendar.MINUTE_MILLIS
import clockharbor.calendar.checkedId
import clockharbor.calendar.offsetMinutes
import clockharbor.calendar.validZonePart
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import kotlin.math.abs

data class Transition(val at: Long, val offsetMinutes: Int)

class ZoneSnapshot(
    val zoneId: String,
    val version: String,
    val from: Long,
    val until: Long,
    val initialOffsetMinutes: Int,
    transitions: List<Transition>,
) {
    val transitions: List<Transition> = java.util.List.copyOf(transitions)
    val sha256: String
    val rulesSha256: String
    val minimumOffset: Int
    val maximumOffset: Int
    internal val offsets: List<Int>
    internal val changes: List<OffsetChange>
    internal val localChanges: List<OffsetChange>
    internal val points: LongArray

    init {
        require(zoneId.length in 1..80 && zoneId.split('/').all(::validZonePart)) { "invalid zone ID" }
        checkedId(version, "zone version")
        require(CivilTime.isMinute(from) && CivilTime.isMinute(until) && from < until) {
            "zone coverage must be a nonempty UTC minute interval"
        }
        require(
            from >= CivilTime.firstInstant.toEpochMilli() - 2 * DAY_MILLIS &&
                until <= CivilTime.endInstant.toEpochMilli() + 2 * DAY_MILLIS,
        ) { "zone coverage is outside the supported time domain" }
        require(this.transitions.size <= 512) { "zone snapshot exceeds 512 transitions" }
        offsetMinutes(initialOffsetMinutes)

        var previousTime = from
        var previousOffset = initialOffsetMinutes
        val changesInOrder = ArrayList<OffsetChange>(this.transitions.size)
        val uniqueOffsets = sortedSetOf(initialOffsetMinutes)

        for (transition in this.transitions) {
            require(transition.at > previousTime && transition.at < until && CivilTime.isMinute(transition.at)) {
                "zone transitions must be minute-aligned, strictly increasing and inside coverage"
            }
            offsetMinutes(transition.offsetMinutes)
            require(transition.offsetMinutes != previousOffset) { "redundant zone transition" }
            require(abs(transition.offsetMinutes - previousOffset) <= 24 * 60) {
                "v1 offset transitions may shift by at most a day"
            }
            val change = OffsetChange(transition.at, previousOffset, transition.offsetMinutes)
            changesInOrder += change
            uniqueOffsets += transition.offsetMinutes
            previousTime = transition.at
            previousOffset = transition.offsetMinutes
        }

        changes = changesInOrder.toList()
        localChanges = changes.sortedBy { it.localStart }
        for ((first, second) in localChanges.zipWithNext()) {
            require(first.localEnd <= second.localStart) { "overlapping local transition ranges" }
        }
        // The shift policy uses the offset immediately after the gap.
        for ((index, change) in changes.withIndex()) {
            if (change.isGap) {
                val following = changes.getOrNull(index + 1)?.at ?: until
                require(change.at + change.width <= following) { "gap shift would cross the following transition" }
            }
        }
        offsets = uniqueOffsets.toList()
        minimumOffset = offsets.first()
        maximumOffset = offsets.last()
        points = changes.map { it.at }.toLongArray()
        sha256 = Digest.text(canonicalText())
        rulesSha256 = ZoneArtifact.rulesDigest(this)
    }

    /**
     * The binding digest has always covered the zone ID and version as well as the rules. Keeping
     * that canonical text stable is what lets stored revisions and occurrence rows keep referring
     * to the artifact they were published against after the payload moves to v2.
     */
    fun canonicalText(): String = buildString {
        appendLine("clockharbor-zone-v1")
        appendLine(zoneId)
        appendLine(version)
        appendLine(from)
        appendLine(until)
        appendLine(initialOffsetMinutes)
        for (change in transitions) {
            append(change.at)
            append(' ')
            appendLine(change.offsetMinutes)
        }
    }

    fun covers(instant: Long): Boolean = instant in from until until

    fun requireCoverage(begin: Long, end: Long) {
        require(begin <= end && begin >= from && end <= until) {
            "zone $zoneId/$version does not cover UTC interval [$begin,$end)"
        }
    }
}

internal data class OffsetChange(val at: Long, val previous: Int, val current: Int) {
    val before: Long get() = at + previous * MINUTE_MILLIS
    val after: Long get() = at + current * MINUTE_MILLIS
    val localStart: Long get() = minOf(before, after)
    val localEnd: Long get() = maxOf(before, after)
    val width: Long get() = localEnd - localStart
    val isGap: Boolean get() = current > previous
    fun contains(nominal: Long): Boolean = nominal in localStart until localEnd
}

object Digest {
    fun text(value: String): String {
        val hash = MessageDigest.getInstance("SHA-256")
        return java.util.HexFormat.of().formatHex(hash.digest(value.toByteArray(StandardCharsets.UTF_8)))
    }
}
