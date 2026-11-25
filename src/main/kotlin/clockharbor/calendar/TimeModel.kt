package clockharbor.calendar

import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle
import java.time.temporal.ChronoUnit

const val MINUTE_MILLIS = 60_000L
const val DAY_MILLIS = 86_400_000L

object CivilTime {
    val firstDate: LocalDate = LocalDate.of(2000, 1, 1)
    val endDate: LocalDate = LocalDate.of(2100, 1, 1)
    val firstInstant: Instant = firstDate.atStartOfDay().toInstant(ZoneOffset.UTC)
    val endInstant: Instant = endDate.atStartOfDay().toInstant(ZoneOffset.UTC)
    private val labelFormat = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm")
        .withResolverStyle(ResolverStyle.STRICT)

    fun instant(text: String): Instant {
        val parsed = Instant.parse(text)
        require(parsed.nano % 1_000_000 == 0) { "UTC timestamp precision exceeds milliseconds" }
        require(parsed >= firstInstant.minus(2, ChronoUnit.DAYS)) { "UTC timestamp is too early" }
        require(parsed < endInstant.plus(2, ChronoUnit.DAYS)) { "UTC timestamp is too late" }
        return parsed
    }

    fun minute(text: String): Long {
        val parsed = instant(text).toEpochMilli()
        require(isMinute(parsed)) { "UTC timestamp must align to a minute" }
        return parsed
    }

    fun label(text: String): LocalDateTime {
        val parsed = LocalDateTime.parse(text, labelFormat)
        require(parsed.toLocalDate() in firstDate..<endDate) { "nominal year must be 2000 through 2099" }
        return parsed
    }

    fun format(label: LocalDateTime): String {
        require(label.second == 0 && label.nano == 0) { "expected a minute-aligned label" }
        return label.format(labelFormat)
    }

    fun millis(label: LocalDateTime): Long = label.toInstant(ZoneOffset.UTC).toEpochMilli()
    fun local(millis: Long): LocalDateTime = LocalDateTime.ofInstant(Instant.ofEpochMilli(millis), ZoneOffset.UTC)
    fun floorMinute(value: Long): Long = Math.floorDiv(value, MINUTE_MILLIS) * MINUTE_MILLIS
    fun ceilMinute(value: Long): Long = floorMinute(value - 1) + MINUTE_MILLIS
    fun endOfCurrentMinute(value: Long): Long = floorMinute(value) + MINUTE_MILLIS
    fun isMinute(value: Long): Boolean = value % MINUTE_MILLIS == 0L
}

private val keyPattern = Regex("[a-zA-Z][a-zA-Z0-9_-]{0,63}")

fun checkedId(value: String, name: String): String {
    require(keyPattern.matches(value)) { "$name must be 1–64 ASCII letters, digits, dashes or underscores" }
    return value
}

fun offsetMinutes(value: Int): Int {
    require(value in -1080..1080) { "offset must lie within ±18 hours" }
    return value
}
