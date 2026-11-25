package clockharbor

import clockharbor.calendar.CivilTime
import clockharbor.calendar.Cron
import java.time.LocalDateTime
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class CalendarTest {
    @Test
    fun sparseRulesAndMonthDayOrWeekday() {
        val cron = Cron.compile("0,30 1 29 2 4")
        val start = LocalDateTime.parse("2024-02-01T00:00")
        val end = LocalDateTime.parse("2024-03-01T00:00")
        val output = cron.between(start, end).map(CivilTime::format).toList()
        val thursdays = listOf("01", "08", "15", "22", "29")
        val reference = thursdays.flatMap { day -> listOf("2024-02-${day}T01:00", "2024-02-${day}T01:30") }
        assertEquals(reference, output)

        val orRule = Cron.compile("0 0 31 2 4")
        assertEquals(thursdays.map { "2024-02-${it}T00:00" }, orRule.between(start, end).map(CivilTime::format).toList())
    }

    @Test
    fun iteratorUsesHalfOpenLocalIntervalsAndStableLists() {
        val cron = Cron.compile("1-12/3,4 10-11 * * *")
        val start = CivilTime.label("2024-09-10T10:02")
        val end = CivilTime.label("2024-09-10T11:04")
        val expected = listOf("10:04", "10:07", "10:10", "11:01").map { "2024-09-10T$it" }
        assertEquals(expected, cron.between(start, end).map(CivilTime::format).toList())
        assertFalse(cron.matches(end.plusSeconds(1)))
        assertTrue(cron.matches(end))
    }

    @Test
    fun rejectsMalformedCalendarWithoutGuessing() {
        for (bad in listOf("0 0 * *", "* * * * 7", "* * 0 * *", "*/0 * * * *", "9-1 * * * *", "*,2 * * * *", "1/2 * * * *")) {
            assertThrows(IllegalArgumentException::class.java, { Cron.compile(bad) }, bad)
        }
        assertThrows(RuntimeException::class.java) { CivilTime.label("2023-02-29T01:00") }
    }
}
