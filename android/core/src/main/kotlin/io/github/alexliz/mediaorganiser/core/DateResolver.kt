package io.github.alexliz.mediaorganiser.core

import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale

enum class DateSource { EXIF, FILENAME, METADATA, MODIFIED }

data class MediaDate(val date: LocalDate, val source: DateSource)

enum class FolderMode { YEAR, YEAR_MONTH, YEAR_MONTH_DAY }

const val UNDATED_FOLDER = "Undated"

class DateResolver(private val today: LocalDate, private val zone: ZoneId) {

    /** Null means [UNDATED_FOLDER]. */
    fun resolve(item: PhoneItem, exif: ExifDates?): MediaDate? {
        if (!item.isVideo && exif != null) {
            listOf(exif.original, exif.digitized, exif.dateTime).forEach { text ->
                text?.let(::exifDate)?.let { return MediaDate(it, DateSource.EXIF) }
            }
        }
        filenameDate(item.name)?.let { return MediaDate(it, DateSource.FILENAME) }
        item.takenMillis?.let(::instantDate)?.let { return MediaDate(it, DateSource.METADATA) }
        item.modifiedSeconds?.let { instantDate(Math.multiplyExact(it.coerceIn(0, MAX_SECONDS), 1000L)) }
            ?.let { return MediaDate(it, DateSource.MODIFIED) }
        return null
    }

    fun filenameDate(name: String): LocalDate? {
        val stem = splitExtension(name).first
        for (pattern in FILENAME_PATTERNS) {
            var match = pattern.regex.find(stem)
            while (match != null) {
                val (a, b, c) = match.destructured
                val date = if (pattern.dayFirst) validDate(c, b, a) else validDate(a, b, c)
                if (date != null) return date
                // Continue one character later, so that overlapping candidates are tried too.
                match = pattern.regex.find(stem, match.range.first + 1)
            }
        }
        return null
    }

    private fun exifDate(text: String): LocalDate? =
        EXIF_DATE.find(text)?.destructured?.let { (y, m, d) -> validDate(y, m, d) }

    /** Zero and negative values mean "unknown" in MediaStore and in video metadata. */
    private fun instantDate(millis: Long): LocalDate? =
        if (millis <= 0) null
        else try {
            Instant.ofEpochMilli(millis).atZone(zone).toLocalDate().takeIf(::plausible)
        } catch (_: DateTimeException) {
            null
        }

    private fun validDate(year: String, month: String, day: String): LocalDate? =
        try {
            LocalDate.of(year.toInt(), month.toInt(), day.toInt()).takeIf(::plausible)
        } catch (_: DateTimeException) {
            null
        }

    private fun plausible(date: LocalDate) = date >= EARLIEST && date <= today.plusDays(1)

    private class FilenamePattern(pattern: String, val dayFirst: Boolean = false) {
        val regex = Regex(pattern)
    }

    private companion object {
        val EARLIEST: LocalDate = LocalDate.of(1970, 1, 1)
        const val MAX_SECONDS = 253_402_300_799L // 9999-12-31
        val EXIF_DATE = Regex("""^\s*(\d{4}):(\d{2}):(\d{2})(?!\d)""")
        val FILENAME_PATTERNS = listOf(
            FilenamePattern("""(?<!\d)(\d{4})[-_](\d{2})[-_](\d{2})(?!\d)"""),
            FilenamePattern(
                """(?<!\d)(\d{4})(\d{2})(\d{2})(?:(?!\d)|(?=(?:[01]\d|2[0-3])[0-5]\d[0-5]\d(?:\d{3})?(?!\d)))""",
            ),
            FilenamePattern("""(?<!\d)(\d{2})[-_](\d{2})[-_](\d{4})(?!\d)""", dayFirst = true),
        )
    }
}

/** The folder for a date, relative to the backup folder. */
fun FolderMode.folderFor(date: LocalDate?): String {
    if (date == null) return UNDATED_FOLDER
    fun number(pattern: String, value: Int) = String.format(Locale.ROOT, pattern, value)
    val year = number("%04d", date.year)
    val month = number("%02d", date.monthValue)
    return when (this) {
        FolderMode.YEAR -> year
        FolderMode.YEAR_MONTH -> "$year/$month"
        FolderMode.YEAR_MONTH_DAY -> "$year/$month/${number("%02d", date.dayOfMonth)}"
    }
}
