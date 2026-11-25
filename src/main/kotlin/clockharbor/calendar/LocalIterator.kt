package clockharbor.calendar

import java.time.LocalDate
import java.time.LocalDateTime

internal class LocalIterator(
    private val cron: Cron,
    private val start: LocalDateTime,
    private val end: LocalDateTime,
) {
    fun labels(): Sequence<LocalDateTime> = sequence {
        var current = maxOf(start.toLocalDate(), CivilTime.firstDate)
        val lastExclusive = minOf(CivilTime.endDate, exclusiveDate(end))
        while (current < lastExclusive) {
            val date = cron.firstMatchingMonth(current, lastExclusive) ?: break
            if (cron.matchesDate(date)) {
                for (hour in cron.hours) {
                    val beginning = date.atTime(hour, 0)
                    if (beginning >= end) {
                        break
                    }
                    if (beginning.plusHours(1) <= start) {
                        continue
                    }
                    for (minute in cron.minutes) {
                        val label = date.atTime(hour, minute)
                        if (label >= end) {
                            break
                        }
                        if (label >= start) {
                            yield(label)
                        }
                    }
                }
            }
            current = date.plusDays(1)
        }
    }

    private fun exclusiveDate(time: LocalDateTime): LocalDate {
        val date = time.toLocalDate()
        return if (time == date.atStartOfDay()) date else date.plusDays(1)
    }
}
