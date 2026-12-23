package io.github.anatoliysolomichev.overyoutube.ui

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private val RU = Locale.forLanguageTag("ru")
private val DAY_MONTH = DateTimeFormatter.ofPattern("d MMM", RU)
private val DAY_MONTH_YEAR = DateTimeFormatter.ofPattern("d MMM yyyy", RU)

/** «5 мин назад», «3 ч назад», «вчера», «4 дн. назад», «12 дек.». */
fun relativeTime(epochSeconds: Double?, nowMillis: Long = System.currentTimeMillis()): String {
    if (epochSeconds == null || epochSeconds <= 0) return ""
    val seconds = nowMillis / 1000 - epochSeconds.toLong()
    return when {
        seconds < 60 -> "только что"
        seconds < 3600 -> "${seconds / 60} мин назад"
        seconds < 86_400 -> "${seconds / 3600} ч назад"
        seconds < 2 * 86_400 -> "вчера"
        seconds < 7 * 86_400 -> "${seconds / 86_400} дн. назад"
        else -> {
            val zone = ZoneId.systemDefault()
            val date = Instant.ofEpochSecond(epochSeconds.toLong()).atZone(zone)
            val thisYear = Instant.ofEpochMilli(nowMillis).atZone(zone).year
            date.format(if (date.year == thisYear) DAY_MONTH else DAY_MONTH_YEAR)
        }
    }
}

/** 48_300_000 → «46 МБ», 3_400_000_000 → «3,2 ГБ». */
fun humanBytes(bytes: Long): String {
    val mb = bytes / 1024.0 / 1024.0
    return when {
        mb < 1 -> "меньше 1 МБ"
        mb < 1024 -> "%.0f МБ".format(RU, mb)
        else -> "%.1f ГБ".format(RU, mb / 1024)
    }
}

/** 75 → «1:15», 3725 → «1:02:05»; withHours — «0:01:15». */
fun clock(totalSeconds: Double, withHours: Boolean = false): String {
    val s = totalSeconds.toLong().coerceAtLeast(0)
    val h = s / 3600
    val m = s % 3600 / 60
    val sec = s % 60
    return if (h > 0 || withHours) "%d:%02d:%02d".format(h, m, sec) else "%d:%02d".format(m, sec)
}

/** Где остановился и сколько всего: «12:34 / 25:00». У ролика от часа обе
 *  половины с часами — «0:12:34 / 1:02:05», чтобы читались одинаково. */
fun clockPair(positionSec: Double, durationSec: Double): String {
    val hours = durationSec >= 3600 || positionSec >= 3600
    return "${clock(positionSec, hours)} / ${clock(durationSec, hours)}"
}

private val SLEEP_HOURS_MINUTES = Regex("""^(\d{1,2})\s*[:ч]\s*(\d{1,2})\s*(м|мин)?$""")
private val SLEEP_MINUTES = Regex("""^(\d{1,4})\s*(м|мин|минут[аы]?)?$""")

/** Своё время таймера сна: «45» или «45 мин» — минуты, «1:30» или «1ч30» —
 *  часы и минуты. Не разобрать, ноль или больше суток — null. */
fun parseSleepMinutes(text: String): Int? {
    val t = text.trim().lowercase()
    val minutes = SLEEP_HOURS_MINUTES.matchEntire(t)?.let { m ->
        val (h, min) = m.destructured
        if (min.toInt() >= 60) return null
        h.toInt() * 60 + min.toInt()
    } ?: SLEEP_MINUTES.matchEntire(t)?.groupValues?.get(1)?.toInt()
    return minutes?.takeIf { it in 1..24 * 60 }
}

/** 45 → «45 мин», 90 → «1 ч 30 мин», 120 → «2 ч». */
fun minutesLabel(minutes: Int): String {
    val h = minutes / 60
    val m = minutes % 60
    return when {
        h == 0 -> "$m мин"
        m == 0 -> "$h ч"
        else -> "$h ч $m мин"
    }
}
