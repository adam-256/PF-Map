package com.pfmap.app.trip

/** Minimal civil-date math on ISO yyyy-MM-dd strings (java.time needs API 26; the app supports 24). */
object Dates {
    private val DOW = arrayOf("Thu", "Fri", "Sat", "Sun", "Mon", "Tue", "Wed") // epoch day 0 was a Thursday
    private val MON = arrayOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")

    fun toEpochDay(iso: String): Long {
        val p = iso.trim().split('-')
        if (p.size != 3) return 0
        val y = p[0].toLongOrNull() ?: return 0
        val m = p[1].toLongOrNull() ?: return 0
        val d = p[2].toLongOrNull() ?: return 0
        return daysFromCivil(y, m, d)
    }

    fun fromEpochDay(day: Long): String {
        val (y, m, d) = civilFromDays(day)
        return "%04d-%02d-%02d".format(y, m, d)
    }

    fun plusDays(iso: String, n: Int): String = fromEpochDay(toEpochDay(iso) + n)

    /** "Sat Jun 6" */
    fun short(iso: String): String {
        val day = toEpochDay(iso)
        val (_, m, d) = civilFromDays(day)
        return "${DOW[Math.floorMod(day, 7L).toInt()]} ${MON[(m - 1).toInt()]} $d"
    }

    /** 1..12 */
    fun month(iso: String): Int = civilFromDays(toEpochDay(iso)).second.toInt()

    fun monthIndex(name: String): Int = MON.indexOfFirst { name.trim().startsWith(it, ignoreCase = true) } + 1

    fun epochMillis(iso: String): Long = toEpochDay(iso) * 86_400_000L

    fun fromEpochMillis(ms: Long): String = fromEpochDay(Math.floorDiv(ms, 86_400_000L))

    // Howard Hinnant's algorithms (proleptic Gregorian).
    private fun daysFromCivil(y0: Long, m: Long, d: Long): Long {
        val y = if (m <= 2) y0 - 1 else y0
        val era = Math.floorDiv(y, 400L)
        val yoe = y - era * 400
        val doy = (153 * (if (m > 2) m - 3 else m + 9) + 2) / 5 + d - 1
        val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
        return era * 146097 + doe - 719468
    }

    private fun civilFromDays(z0: Long): Triple<Long, Long, Long> {
        val z = z0 + 719468
        val era = Math.floorDiv(z, 146097L)
        val doe = z - era * 146097
        val yoe = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365
        val doy = doe - (365 * yoe + yoe / 4 - yoe / 100)
        val mp = (5 * doy + 2) / 153
        val d = doy - (153 * mp + 2) / 5 + 1
        val m = if (mp < 10) mp + 3 else mp - 9
        val y = yoe + era * 400 + if (m <= 2) 1 else 0
        return Triple(y, m, d)
    }
}
