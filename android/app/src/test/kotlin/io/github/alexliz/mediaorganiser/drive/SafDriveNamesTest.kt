package io.github.alexliz.mediaorganiser.drive

import io.github.alexliz.mediaorganiser.core.DocId
import io.github.alexliz.mediaorganiser.core.DriveError
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.IOException

class SafDriveNamesTest {
    @Test
    fun `document IDs at the root of a drive and below`() {
        assertEquals(DocId("1A2B-3C4D:x"), SafDrive.childId(DocId("1A2B-3C4D:"), "x"))
        assertEquals(DocId("1A2B-3C4D:a/x"), SafDrive.childId(DocId("1A2B-3C4D:a"), "x"))
        assertEquals(DocId("1A2B-3C4D:"), SafDrive.parentOf(DocId("1A2B-3C4D:x")))
        assertEquals(DocId("1A2B-3C4D:a"), SafDrive.parentOf(DocId("1A2B-3C4D:a/x")))
        assertEquals("x", SafDrive.nameOf(DocId("1A2B-3C4D:x")))
        assertEquals("", SafDrive.nameOf(DocId("1A2B-3C4D:")))
    }

    @Test
    fun `errors that only arrive as text`() {
        fun of(text: String) = SafDrive.errorOf(IllegalStateException("Failed to touch /x: java.io.IOException: $text"))
        assertEquals(DriveError.FULL, of("open failed: ENOSPC (No space left on device)"))
        assertEquals(DriveError.READ_ONLY, SafDrive.errorOf(IOException(IOException("Read-only file system"))))
        assertEquals(DriveError.FILE_TOO_LARGE, of("EFBIG"))
        assertEquals(DriveError.IO, of("Input/output error"))
    }
}
