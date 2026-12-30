package io.github.alexliz.mediaorganiser.core

import io.github.alexliz.mediaorganiser.core.fake.Call
import io.github.alexliz.mediaorganiser.core.fake.Fault
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CopierTest {
    private val world = World()
    private val phone = world.phone

    @After
    fun `nothing unsafe was done`() {
        world.assertSafe()
        assertEquals(0, world.drive.openFiles)
    }

    private fun outcome(result: BackupResult, path: String) = result.items.single { it.item.path == path }

    /** Plans without faults, then copies with them. */
    private fun backupWith(fault: (Call) -> Fault?): BackupResult {
        val plan = world.plan()
        world.connect().fault = fault
        return world.copy(plan)
    }

    @Test
    fun `AC-18 files are copied exactly, into folders by date`() {
        phone.put("DCIM/IMG_20240315.jpg", ByteArray(3_000_000) { (it * 7).toByte() })
        phone.put("DCIM/exif.jpg", "e".toByteArray(), exif = ExifDates("2019:02:03 04:05:06", null, null))
        phone.put("DCIM/undated.jpg", "u!".toByteArray(), modifiedSeconds = null)
        phone.put("Movies/clip.mp4", "clip".toByteArray(), isVideo = true, takenMillis = 1_577_836_800_000)
        val result = world.backup()
        assertTrue(result.isComplete)
        assertEquals(
            setOf("2024/03/IMG_20240315.jpg", "2019/02/exif.jpg", "Undated/undated.jpg", "2020/01/clip.mp4"),
            world.stored().keys,
        )
        world.assertAllStoredOnce()
        assertEquals(3_000_007, result.bytesCopied)
        val index = world.index()
        assertEquals(world.stored().mapValues { sha256(it.value) }, index.files.mapValues { it.value.sha256 })
        assertEquals(DateSource.EXIF, index.files.getValue("2019/02/exif.jpg").dateSource)
        assertEquals(emptySet<String>(), index.suspect)
        assertEquals(emptyList<String>(), world.incoming())
    }

    @Test
    fun `AC-5 and AC-20 existing files are kept and names that differ only in case get a suffix`() {
        world.disk.put("${World.BACKUP}/2023/11/IMG.jpg", "existing, edited".toByteArray())
        phone.put("DCIM/A/img.JPG", "first")
        phone.put("DCIM/B/IMG.jpg", "second")
        phone.put("DCIM/C/a:b.jpg", "third!!")
        assertTrue(world.backup().isComplete)
        val stored = world.stored().mapValues { String(it.value) }
        assertEquals("existing, edited", stored["2023/11/IMG.jpg"])
        assertEquals("first", stored["2023/11/img_1.JPG"])
        assertEquals("second", stored["2023/11/IMG_2.jpg"])
        assertEquals("third!!", stored["2023/11/a_b.jpg"])
        assertTrue(world.index().sources.any { it.item.path == "DCIM/C/a:b.jpg" })
    }

    @Test
    fun `a file that appeared after the scan is not overwritten`() {
        phone.put("DCIM/a.jpg", "phone")
        val plan = world.plan()
        world.disk.put("${World.BACKUP}/2023/11/a.jpg", "new on drive".toByteArray())
        assertTrue(world.copy(plan).isComplete)
        assertEquals(setOf("2023/11/a.jpg", "2023/11/a_1.jpg"), world.stored().keys)
        assertEquals("new on drive", String(world.stored().getValue("2023/11/a.jpg")))
    }

    @Test
    fun `AC-28 and AC-29 duplicates are stored once with every path, edits are added`() {
        phone.put("DCIM/a.jpg", "same")
        phone.put("Pictures/b.jpg", "same")
        val result = world.backup()
        assertTrue(result.isComplete)
        assertEquals(2, result.copied)
        assertEquals(1, world.stored().size)
        assertEquals(setOf("DCIM/a.jpg", "Pictures/b.jpg"), world.index().sources.map { it.item.path }.toSet())

        phone.rename("DCIM/a.jpg", "DCIM/new name.jpg")
        phone.put("Pictures/b.jpg", "SAME")
        world.backup()
        assertEquals(setOf("same", "SAME"), world.stored().values.map(::String).toSet())
        assertEquals(2, world.stored().size)
        assertTrue(world.index().sources.any { it.item.path == "DCIM/new name.jpg" })
    }

    @Test
    fun `AC-30 the index is rebuilt after any damage`() {
        repeat(4) { phone.put("DCIM/$it.jpg", "content $it") }
        phone.put("Pictures/copy.jpg", "content 0")
        world.backup()
        val run = world.runFiles().single()
        val lines = String(world.disk.files().getValue(run)).lines().dropLast(1)
        for (damagedLine in lines.indices) {
            world.runFiles().forEach(world.disk::delete)
            val text = lines.mapIndexed { i, line -> if (i == damagedLine) line.drop(1) + "?" else line }
            world.disk.put(run, text.joinToString("\n", postfix = "\n").toByteArray())
            world.connect()
            assertTrue(world.backup().isComplete)
            world.assertAllStoredOnce()
            phone.opened.clear()
            assertEquals(5, world.plan().alreadyBackedUp)
            assertEquals("line $damagedLine", emptyList<String>(), phone.opened)
        }
        world.runFiles().forEach(world.disk::delete)
        assertTrue(world.backup().isComplete)
        world.assertAllStoredOnce()
        assertEquals(5, world.index().sources.size)
    }

    @Test
    fun `a run with nothing to write leaves the drive alone`() {
        phone.put("DCIM/a.jpg", "a")
        world.backup()
        val before = world.disk.files().keys
        assertTrue(world.backup().isComplete)
        assertEquals(before, world.disk.files().keys)
    }

    @Test
    fun `AC-21 a differing read-back is reported, and the third stops the run`() {
        repeat(5) { phone.put("DCIM/$it.jpg", "content $it") }
        val plan = world.plan()
        world.connect().corruptReadBack = { it.endsWith("/2.partial") }
        val one = world.copy(plan)
        assertNull(one.stopped)
        assertFalse(one.isComplete)
        assertEquals(4, one.copied)
        assertEquals(Outcome.FAILED, outcome(one, "DCIM/1.jpg").outcome)

        val second = World()
        repeat(5) { second.phone.put("DCIM/$it.jpg", "content $it") }
        second.drive.corruptReadBack = { it.endsWith(".partial") }
        val all = second.backup()
        assertEquals(StopReason.DRIVE_FAULTY, all.stopped)
        assertEquals(3, all.items.count { it.outcome == Outcome.FAILED })
        assertEquals(2, all.items.count { it.outcome == Outcome.NOT_ATTEMPTED })
        assertEquals(0, second.stored().size)
    }

    @Test
    fun `AC-22 a failed sync fails the file`() {
        phone.put("DCIM/a.jpg", "a")
        phone.put("DCIM/b.jpg", "bb")
        val result = backupWith { if (it.name == "sync" && it.path.endsWith("/1.partial")) Fault.Fail(DriveError.IO) else null }
        assertEquals(Outcome.FAILED, outcome(result, "DCIM/a.jpg").outcome)
        assertEquals(setOf("2023/11/b.jpg"), world.stored().keys)
        assertFalse(result.isComplete)
    }

    @Test
    fun `AC-23 a file too large for the format is reported, the others are copied`() {
        phone.put("DCIM/big.mp4", ByteArray(5000))
        phone.put("DCIM/small.jpg", "small")
        world.disk.maxFileBytes = 4000
        val result = world.backup()
        assertNull(result.stopped)
        assertEquals("Too large for this drive's format.", outcome(result, "DCIM/big.mp4").message)
        assertEquals(setOf("2023/11/small.jpg"), world.stored().keys)

        world.disk.maxFileBytes = Long.MAX_VALUE
        val synced = backupWith {
            if (it.name == "sync" && it.path.endsWith("/1.partial")) Fault.Fail(DriveError.FILE_TOO_LARGE) else null
        }
        assertNull(synced.stopped)
        assertEquals(1, world.stored().size)
    }

    @Test
    fun `AC-24 a phone file that changes is reported and not stored`() {
        phone.put("DCIM/a.jpg", "a")
        phone.changesWhileReading += "DCIM/a.jpg"
        val result = world.backup()
        assertEquals("Changed while being copied.", result.items.single().message)
        phone.changesWhileReading.clear()

        phone.put("DCIM/a.jpg", "one")
        phone.put("DCIM/b.jpg", "two")
        val plan = world.plan()
        phone.entries.values.forEach { it.bytes = "new".toByteArray() }
        assertTrue(world.copy(plan).items.all { it.message == "Changed while being copied." })
        assertEquals(0, world.stored().size)
        assertEquals(emptyList<String>(), world.incoming())
    }

    @Test
    fun `AC-26 cancelling stops within one buffer and keeps finished files`() {
        phone.put("DCIM/a.jpg", "a")
        phone.put("DCIM/b.jpg", ByteArray(5 shl 20))
        phone.put("DCIM/c.jpg", "ccc")
        var reads = 0
        phone.onRead = {
            if (it == "DCIM/b.jpg") {
                reads++
                world.cancelled = true
            }
        }
        val result = world.backup()
        assertEquals(1, reads)
        assertEquals(StopReason.CANCELLED, result.stopped)
        assertFalse(result.isComplete)
        assertEquals(setOf("2023/11/a.jpg"), world.stored().keys)
        assertEquals(2, result.items.count { it.outcome == Outcome.NOT_ATTEMPTED })
        assertEquals(emptyList<String>(), world.incoming())
        assertEquals("the run closed normally", emptySet<String>(), world.index().suspect)
    }

    @Test
    fun `AC-48 the third drive error stops the run, phone errors do not count`() {
        repeat(8) { phone.put("DCIM/$it.jpg", "content $it".repeat(it + 1)) }
        phone.failsWhileReading += listOf("DCIM/0.jpg", "DCIM/1.jpg")
        phone.unreadable += listOf("DCIM/2.jpg", "DCIM/3.jpg")
        val phoneOnly = world.backup()
        assertNull(phoneOnly.stopped)
        assertEquals(4, phoneOnly.copied)

        phone.failsWhileReading.clear()
        phone.unreadable.clear()
        val result = backupWith { if (it.name == "write" && it.path.endsWith(".partial")) Fault.Fail(DriveError.IO) else null }
        assertEquals(StopReason.DRIVE_FAULTY, result.stopped)
        assertEquals(3, result.items.count { it.outcome == Outcome.FAILED })
        assertEquals(1, result.items.count { it.outcome == Outcome.NOT_ATTEMPTED })
    }

    @Test
    fun `a full or read-only drive stops the run`() {
        repeat(3) { phone.put("DCIM/$it.jpg", "content $it") }
        mapOf(DriveError.FULL to StopReason.DRIVE_FULL, DriveError.READ_ONLY to StopReason.DRIVE_READ_ONLY).forEach { (error, reason) ->
            val result = backupWith { if (it.name == "write" && it.path.endsWith(".partial")) Fault.Fail(error) else null }
            assertEquals(reason, result.stopped)
            assertEquals(2, result.items.count { it.outcome == Outcome.NOT_ATTEMPTED })
        }
    }

    @Test
    fun `an index that cannot be written stops the run after the current file`() {
        repeat(3) { phone.put("DCIM/$it.jpg", "content $it") }
        val result = backupWith { if (it.name == "write" && it.path.endsWith(".tsv")) Fault.Fail(DriveError.IO) else null }
        assertEquals(StopReason.INDEX_NOT_SAVED, result.stopped)
        assertEquals(1, result.copied)
        val atEnd = backupWith { if (it.name == "sync" && it.path.endsWith(".tsv")) Fault.Fail(DriveError.IO) else null }
        assertEquals(StopReason.INDEX_NOT_SAVED, atEnd.stopped)
        assertFalse(atEnd.isComplete)
        world.connect()
        assertTrue(world.backup().isComplete)
        world.assertAllStoredOnce()
    }

    @Test
    fun `AC-46 a drive that drops out and returns stops the run`() {
        repeat(4) { phone.put("DCIM/$it.jpg", "content $it") }
        val plan = world.plan()
        // During any call on an open file; other calls on the fake cannot notice that the drive was away.
        var dropped = 0
        val result = run {
            world.connect().fault = { call ->
                if (dropped == 0 && call.name == "write" && call.path.endsWith("/2.partial")) {
                    dropped = call.number
                    Fault.DisappearAndReturn
                } else null
            }
            world.copy(plan)
        }
        assertEquals(StopReason.DRIVE_GONE, result.stopped)
        assertEquals(1, result.copied)
        val changing = setOf("write", "createFile", "createFolder", "rename", "move", "deleteFile")
        assertEquals(emptyList<Call>(), world.drive.calls.drop(dropped).filter { it.name in changing })
    }

    @Test
    fun `AC-35 every condition of a complete backup, one at a time`() {
        val done = phone.put("DCIM/a.jpg", "a")
        phone.put("DCIM/empty.jpg", "")
        val result = world.backup()
        assertTrue(result.isComplete)
        assertEquals(1, result.plan.empty.size)
        StopReason.entries.forEach { assertFalse("$it", result.copy(stopped = it).isComplete) }
        assertFalse(result.copy(accessStillFull = false).isComplete)
        listOf(Outcome.FAILED, Outcome.NOT_ATTEMPTED).forEach {
            assertFalse("$it", result.copy(items = listOf(ItemResult(done, it, null, null))).isComplete)
        }
        assertFalse("an item without a result", result.copy(items = emptyList()).isComplete)
        val issue = listOf(Issue("x", "y"))
        assertFalse(result.copy(plan = result.plan.copy(tooLarge = listOf(done))).isComplete)
        assertFalse(result.copy(plan = result.plan.copy(issues = issue)).isComplete)
        assertFalse(result.copy(plan = result.plan.copy(listing = result.plan.listing.copy(issues = issue))).isComplete)
        assertTrue(result.copy(plan = result.plan.copy(damaged = listOf("x"))).isComplete)
    }

    @Test
    fun `AC-11 a volume that cannot be listed prevents a complete result`() {
        phone.put("DCIM/a.jpg", "a")
        phone.issues += Issue("1a2b-3c4d", "Could not be listed")
        assertFalse(world.backup().isComplete)
        assertFalse("also without new files", world.backup().isComplete)
    }

    @Test
    fun `a sha256 known from the scan is verified, and 51 name conflicts are too many`() {
        for (i in 0..50) {
            world.disk.put("${World.BACKUP}/2023/11/" + SafeName.withSuffix("a.jpg", i), "x".repeat(i + 10).toByteArray())
        }
        phone.put("DCIM/a.jpg", "a")
        assertEquals(Outcome.FAILED, world.backup().items.single().outcome)
        assertEquals(51, world.stored().size)
        assertEquals(emptyList<String>(), world.incoming())
    }
}
