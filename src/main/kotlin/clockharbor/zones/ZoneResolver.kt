package clockharbor.zones

import clockharbor.calendar.CivilTime
import clockharbor.calendar.FoldPolicy
import clockharbor.calendar.GapPolicy
import clockharbor.calendar.MINUTE_MILLIS
import java.time.LocalDateTime

enum class Decision { NORMAL, FOLD_EARLY, FOLD_LATE, GAP_SHIFT, GAP_SKIP }

data class Resolution(
    val ordinal: Int,
    val anchor: Long,
    val due: Long?,
    val offsetMinutes: Int?,
    val policy: Decision,
)

class ZoneResolver(private val snapshot: ZoneSnapshot) {
    val minimumOffsetMillis: Long = snapshot.minimumOffset * MINUTE_MILLIS
    val maximumOffsetMillis: Long = snapshot.maximumOffset * MINUTE_MILLIS

    fun offsetAt(utc: Long): Int {
        require(snapshot.covers(utc)) { "UTC time is outside the bound zone snapshot" }
        val result = snapshot.points.binarySearch(utc)
        val changeIndex = if (result >= 0) result else -result - 2
        return snapshot.changes.getOrNull(changeIndex)?.current ?: snapshot.initialOffsetMinutes
    }

    fun actualLabel(utc: Long): LocalDateTime {
        return CivilTime.local(utc + offsetAt(utc) * MINUTE_MILLIS)
    }

    fun resolve(label: LocalDateTime, gap: GapPolicy, fold: FoldPolicy): List<Resolution> {
        val nominal = CivilTime.millis(label)
        val transition = localTransition(nominal)
        if (transition?.isGap == true) {
            return listOf(resolveGap(nominal, transition, gap))
        }
        if (transition != null) {
            val early = nominal - transition.previous * MINUTE_MILLIS
            val late = nominal - transition.current * MINUTE_MILLIS
            val first = Resolution(0, early, early, transition.previous, Decision.FOLD_EARLY)
            val second = Resolution(1, late, late, transition.current, Decision.FOLD_LATE)
            return when (fold) {
                FoldPolicy.EARLY -> listOf(first)
                FoldPolicy.LATE -> listOf(second)
                FoldPolicy.BOTH -> listOf(first, second)
            }
        }
        for (offset in snapshot.offsets) {
            val instant = nominal - offset * MINUTE_MILLIS
            if (snapshot.covers(instant) && offsetAt(instant) == offset) {
                return listOf(Resolution(0, instant, instant, offset, Decision.NORMAL))
            }
        }
        // Projection enumerates a superset of labels near UTC boundaries.
        // Its requested UTC interval is checked against coverage independently.
        return emptyList()
    }

    private fun localTransition(nominal: Long): OffsetChange? {
        val changes = snapshot.localChanges
        var low = 0
        var high = changes.size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (changes[mid].localStart <= nominal) {
                low = mid + 1
            } else {
                high = mid
            }
        }
        return changes.getOrNull(low - 1)?.takeIf { it.contains(nominal) }
    }

    private fun resolveGap(nominal: Long, change: OffsetChange, policy: GapPolicy): Resolution {
        if (policy == GapPolicy.SKIP) {
            return Resolution(0, change.at, null, null, Decision.GAP_SKIP)
        }
        val shifted = nominal + change.width
        val instant = shifted - change.current * MINUTE_MILLIS
        return Resolution(0, instant, instant, change.current, Decision.GAP_SHIFT)
    }
}
