package clockharbor.calendar

import java.time.LocalDate
import java.time.LocalDateTime
import java.time.YearMonth

class Cron private constructor(
    val expression: String,
    private val minute: CronField,
    private val hour: CronField,
    private val day: CronField,
    private val month: CronField,
    private val weekday: CronField,
) {
    internal val minutes = minute.members()
    internal val hours = hour.members()

    fun matches(label: LocalDateTime): Boolean {
        return label.second == 0 && label.nano == 0 &&
            label.minute in minute && label.hour in hour && matchesDate(label.toLocalDate())
    }

    internal fun matchesDate(date: LocalDate): Boolean {
        if (date.monthValue !in month) {
            return false
        }
        val dayMatches = date.dayOfMonth in day
        val weekdayMatches = date.dayOfWeek.value % 7 in weekday
        return when {
            day.wildcard && weekday.wildcard -> true
            day.wildcard -> weekdayMatches
            weekday.wildcard -> dayMatches
            else -> dayMatches || weekdayMatches
        }
    }

    internal fun firstMatchingMonth(from: LocalDate, endExclusive: LocalDate): LocalDate? {
        var candidate = from
        while (candidate < endExclusive && candidate.monthValue !in month) {
            candidate = YearMonth.from(candidate).plusMonths(1).atDay(1)
        }
        return candidate.takeIf { it < endExclusive }
    }

    fun between(from: LocalDateTime, until: LocalDateTime): Sequence<LocalDateTime> {
        return LocalIterator(this, from, until).labels()
    }

    companion object {
        fun compile(expression: String): Cron {
            require(expression.length in 5..512 && expression.none { it == '\n' || it == '\r' }) {
                "invalid cron length or line break"
            }
            val fields = expression.trim().split(Regex("[ \\t]+"))
            require(fields.size == 5) { "cron requires minute, hour, month day, month and weekday" }
            return Cron(
                fields.joinToString(" "),
                CronField.parse(fields[0], 0, 59, "minute"),
                CronField.parse(fields[1], 0, 23, "hour"),
                CronField.parse(fields[2], 1, 31, "day of month"),
                CronField.parse(fields[3], 1, 12, "month"),
                CronField.parse(fields[4], 0, 6, "day of week"),
            )
        }
    }
}
