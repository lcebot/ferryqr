package io.github.lcebot.ferryqr.history

import android.content.Context
import android.text.format.DateFormat
import android.text.format.DateUtils
import io.github.lcebot.ferryqr.R
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Date

/** How history names a day: as today, as yesterday, or by its date. */
enum class DayName { TODAY, YESTERDAY, DATE }

/**
 * The days history speaks of, in the phone's time zone: the day a scan was made on, which the
 * history page groups its entries by, and how that day is named, which the page's day headers and
 * the message telling that a code was scanned before share, so both always name a day alike.
 */
object HistoryDays {
    /** The day [time] falls on. */
    fun of(time: Long, zone: ZoneId = ZoneId.systemDefault()): LocalDate = Instant.ofEpochMilli(time).atZone(zone).toLocalDate()

    /** How [day] is named, seen from [today]. */
    fun name(day: LocalDate, today: LocalDate = LocalDate.now()): DayName = when (day) {
        today -> DayName.TODAY
        today.minusDays(1) -> DayName.YESTERDAY
        else -> DayName.DATE
    }

    /** The time of day of [time], in the phone's own 12 or 24 hour format. */
    fun time(context: Context, time: Long): String = DateFormat.getTimeFormat(context).format(Date(time))

    /**
     * The date of [time] as the phone writes dates, with [flags] of [DateUtils] beside. Given no
     * year flag, [DateUtils] writes the year only when it is not this year.
     */
    fun date(context: Context, time: Long, flags: Int = 0): String =
        DateUtils.formatDateTime(context, time, DateUtils.FORMAT_SHOW_DATE or flags)

    /**
     * That a code was scanned before, at [time], named by its day as the day headers name it, at the
     * time of day in the phone's own 12 or 24 hour format.
     */
    fun scannedBefore(context: Context, time: Long): String {
        val clock = this.time(context, time)
        return when (name(of(time))) {
            DayName.TODAY -> context.getString(R.string.scanned_before_today, clock)
            DayName.YESTERDAY -> context.getString(R.string.scanned_before_yesterday, clock)
            DayName.DATE -> context.getString(R.string.scanned_before_on, date(context, time), clock)
        }
    }
}
