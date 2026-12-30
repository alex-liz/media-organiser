package io.github.alexliz.mediaorganiser.core

import io.github.alexliz.mediaorganiser.core.fake.FakeDisk
import io.github.alexliz.mediaorganiser.core.fake.FakeDrive
import io.github.alexliz.mediaorganiser.core.fake.Fault
import io.github.alexliz.mediaorganiser.core.fake.ProcessStopped
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupFolderTest {
    private val disk = FakeDisk()
    private fun locate(path: String = "", name: String? = null) = BackupFolder.locateOrCreate(FakeDrive(disk, path), name)

    @Test
    fun `AC-14 the existing backup is reused from every starting point`() {
        val created = locate()
        assertTrue(created.isNew)
        assertEquals("Media Organiser Backup", created.root.value)
        listOf(locate(), locate("Media Organiser Backup", "Media Organiser Backup")).forEach {
            assertFalse(it.isNew)
            assertEquals(created.backupId, it.backupId)
            assertEquals(created.root, it.root)
        }
        assertEquals(1, disk.files().size)
    }

    @Test
    fun `AC-14 a backup in a renamed folder is reused when that folder is chosen`() {
        val id = locate().backupId
        disk.moveOnComputer("Media Organiser Backup/.media-organiser/backup.txt", "Mine/.media-organiser/backup.txt")
        assertEquals(id, locate("Mine", "Mine").backupId)
    }

    @Test
    fun `a backup folder without its ID gets a new one and keeps its files`() {
        disk.put("Media Organiser Backup/2024/03/a.jpg", byteArrayOf(1))
        assertTrue(locate().isNew)
        assertEquals("Media Organiser Backup", locate("Media Organiser Backup", "Media Organiser Backup").root.value)
        assertEquals(2, disk.files().size)
    }

    @Test
    fun `newer formats and damaged IDs are refused and left alone`() {
        val path = "Media Organiser Backup/.media-organiser/backup.txt"
        listOf("media-organiser-backup\t2\tabc\n" to "newer version", "\u0000\u0000" to "damaged", "" to "damaged").forEach { (text, message) ->
            disk.put(path, text.toByteArray())
            val e = assertThrows(BackupException::class.java) { locate() }
            assertTrue(e.message, message in e.message!!)
            assertEquals(text, String(disk.files().getValue(path)))
        }
    }

    @Test
    fun `AC-16 a read-only drive is reported as such`() {
        DriveError.entries.filter { it == DriveError.READ_ONLY || it == DriveError.IO }.forEach { error ->
            val drive = FakeDrive(disk).apply { fault = { if (it.name.startsWith("create")) Fault.Fail(error) else null } }
            val e = assertThrows(DriveException::class.java) { BackupFolder.locateOrCreate(drive, null) }
            assertEquals(DriveError.READ_ONLY, e.error)
        }
        assertTrue(disk.files().isEmpty())
    }

    @Test
    fun `creating the ID survives a stop at every call`() {
        var n = 1
        while (true) {
            val disk = FakeDisk()
            val drive = FakeDrive(disk).apply { fault = { if (it.number == n) Fault.StopProcessAfter else null } }
            val finished = try {
                BackupFolder.locateOrCreate(drive, null)
                true
            } catch (_: ProcessStopped) {
                false
            }
            val located = BackupFolder.locateOrCreate(FakeDrive(disk), null)
            assertEquals(located.backupId, BackupFolder.readId(FakeDrive(disk, located.root.value)))
            assertEquals(1, disk.files().size)
            if (finished) break
            n++
        }
        assertTrue(n > 10)
    }
}
