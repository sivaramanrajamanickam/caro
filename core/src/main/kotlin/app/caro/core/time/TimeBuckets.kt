package app.caro.core.time

import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.MonthDay
import java.time.ZoneId
import java.time.ZonedDateTime

/** Which days are the weekend. Kedah, Kelantan and Terengganu rest on Friday and Saturday. */
enum class WeekendRule(val restDays: Set<DayOfWeek>) {
    SAT_SUN(setOf(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY)),
    FRI_SAT(setOf(DayOfWeek.FRIDAY, DayOfWeek.SATURDAY)),
}

/**
 * Public-holiday calendar. Built-in: only the fixed-date national holidays (their dates never move).
 * Moving holidays (Hari Raya, CNY, Deepavali, Wesak...) and state holidays are added by the user
 * in Settings, so nothing here is guessed.
 */
class HolidayCalendar(private val extraDates: Set<LocalDate> = emptySet()) {
    private val fixed = setOf(
        MonthDay.of(1, 1),   // New Year's Day (most states)
        MonthDay.of(5, 1),   // Labour Day
        MonthDay.of(8, 31),  // National Day
        MonthDay.of(9, 16),  // Malaysia Day
        MonthDay.of(12, 25), // Christmas
    )
    fun isHoliday(d: LocalDate) = d in extraDates || MonthDay.from(d) in fixed
}

/**
 * Time keys used everywhere in CARO.
 * - bucket: 15-minute slot of the local day, 0..95
 * - dayKey: 1..7 = ISO day of week, 8 = public holiday
 */
data class TimeKey(val dayKey: Int, val bucket: Int) {
    val isHoliday get() = dayKey == HOLIDAY
    companion object { const val HOLIDAY = 8; const val BUCKETS = 96 }
}

class TimeContext(
    val zone: ZoneId = ZoneId.of("Asia/Kuala_Lumpur"),
    val weekend: WeekendRule = WeekendRule.SAT_SUN,
    val holidays: HolidayCalendar = HolidayCalendar(),
) {
    fun keyOf(epochMs: Long): TimeKey {
        val t = ZonedDateTime.ofInstant(Instant.ofEpochMilli(epochMs), zone)
        val day = if (holidays.isHoliday(t.toLocalDate())) TimeKey.HOLIDAY else t.dayOfWeek.value
        return TimeKey(day, (t.hour * 60 + t.minute) / 15)
    }

    /** Days that behave alike: workdays together, rest days + holidays together. */
    fun isWorkday(dayKey: Int): Boolean = dayKey != TimeKey.HOLIDAY && dayKey !in weekend.restDays.map { it.value }

    fun groupOf(dayKey: Int): Set<Int> {
        val rest = weekend.restDays.map { it.value }.toSet() + TimeKey.HOLIDAY
        return if (dayKey in rest) rest else (1..7).toSet() - rest
    }

    fun localTime(epochMs: Long): ZonedDateTime = ZonedDateTime.ofInstant(Instant.ofEpochMilli(epochMs), zone)
}

fun bucketDistance(a: Int, b: Int): Int {
    val d = Math.abs(a - b)
    return minOf(d, TimeKey.BUCKETS - d)
}
