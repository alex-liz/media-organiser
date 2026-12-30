package io.github.alexliz.mediaorganiser.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

class DateResolverTest {
    private val resolver = DateResolver(TODAY, UTC)
    private val none = ExifDates(null, null, null)

    @Test
    fun `AC-1 dates in filenames`() {
        listOf(
            "IMG_20240315.jpg", "20240315_143022.mp4", "VID-20240315-WA0001.mp4", "20240315143022.jpg",
            "photo_2024-03-15.jpg", "15-03-2024.jpg", "20240315143022123.jpg",
        ).forEach { assertEquals(it, LocalDate.of(2024, 3, 15), resolver.filenameDate(it)) }
    }

    @Test
    fun `AC-2 numbers that are not dates`() {
        listOf("99912-03-20245", "1710500000000", "20241345", "0101-01-01", "20991231", "20240315993022").forEach {
            assertNull(it, resolver.filenameDate("$it.jpg"))
            assertNull(it, resolver.filenameDate(it))
        }
        assertEquals(LocalDate.of(2024, 3, 15), resolver.filenameDate("x_1234-56-78_2024-03-15"))
    }

    @Test
    fun `range is 1970 to tomorrow`() {
        assertEquals(LocalDate.of(1970, 1, 1), resolver.filenameDate("1970-01-01.jpg"))
        assertNull(resolver.filenameDate("1969-12-31.jpg"))
        assertEquals(TODAY.plusDays(1), resolver.filenameDate("2026-12-29.jpg"))
        assertNull(resolver.filenameDate("2026-12-30.jpg"))
    }

    @Test
    fun `AC-3 source order`() {
        val taken = 1_577_836_800_000 // 2020-01-01
        val modified = 1_609_459_200L // 2021-01-01
        val all = item("DCIM/IMG_20240315.jpg", takenMillis = taken, modifiedSeconds = modified)
        val exif = ExifDates("2018:05:06 23:59:59", "2017:01:01 00:00:00", "2016:01:01 00:00:00")
        assertEquals(MediaDate(LocalDate.of(2018, 5, 6), DateSource.EXIF), resolver.resolve(all, exif))
        assertEquals(DateSource.FILENAME, resolver.resolve(all.copy(isVideo = true), exif)?.source)
        assertEquals(DateSource.FILENAME, resolver.resolve(all, none)?.source)
        val unnamed = all.copy(name = "a.jpg")
        assertEquals(MediaDate(LocalDate.of(2020, 1, 1), DateSource.METADATA), resolver.resolve(unnamed, null))
        assertEquals(
            MediaDate(LocalDate.of(2021, 1, 1), DateSource.MODIFIED),
            resolver.resolve(unnamed.copy(takenMillis = null), none),
        )
    }

    @Test
    fun `AC-3 an invalid tag falls through`() {
        val photo = item("a.jpg", modifiedSeconds = 1_609_459_200L)
        listOf("0000:00:00 00:00:00", "    :  :     :  :  ", "2024:02:30 10:00:00", "2090:01:01 00:00:00", "garbage", "")
            .forEach {
                assertEquals(it, LocalDate.of(2017, 1, 2),
                    resolver.resolve(photo, ExifDates(it, "2017:01:02 03:04:05", "2016:01:01 00:00:00"))?.date)
                assertEquals(it, LocalDate.of(2016, 1, 1),
                    resolver.resolve(photo, ExifDates(it, it, "2016:01:01 00:00:00"))?.date)
                assertEquals(it, DateSource.MODIFIED, resolver.resolve(photo, ExifDates(it, it, it))?.source)
            }
    }

    @Test
    fun `AC-4 no valid date`() {
        val undated = item("a.jpg")
        assertNull(resolver.resolve(undated, null))
        assertNull(resolver.resolve(undated.copy(takenMillis = -2_082_844_800_000, modifiedSeconds = 0), none))
        assertNull(resolver.resolve(undated.copy(takenMillis = Long.MAX_VALUE, modifiedSeconds = Long.MAX_VALUE), none))
        FolderMode.entries.forEach { assertEquals("Undated", it.folderFor(null)) }
    }

    @Test
    fun `instants use the phone's zone and EXIF does not`() {
        val tokyo = DateResolver(TODAY, ZoneId.of("Asia/Tokyo"))
        val photo = item("a.jpg", takenMillis = 1_577_833_200_000) // 2019-12-31T23:00Z
        assertEquals(LocalDate.of(2020, 1, 1), tokyo.resolve(photo, null)?.date)
        assertEquals(LocalDate.of(2019, 12, 31), resolver.resolve(photo, null)?.date)
        assertEquals(LocalDate.of(2019, 12, 31), tokyo.resolve(photo, ExifDates("2019:12:31 23:00:00", null, null))?.date)
    }

    @Test
    fun folders() {
        val date = LocalDate.of(2024, 3, 5)
        assertEquals("2024", FolderMode.YEAR.folderFor(date))
        assertEquals("2024/03", FolderMode.YEAR_MONTH.folderFor(date))
        assertEquals("2024/03/05", FolderMode.YEAR_MONTH_DAY.folderFor(date))
    }
}
