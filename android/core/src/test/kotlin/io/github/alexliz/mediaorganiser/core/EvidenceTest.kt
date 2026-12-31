package io.github.alexliz.mediaorganiser.core

import io.github.alexliz.mediaorganiser.core.fake.Fault
import io.github.alexliz.mediaorganiser.core.fake.ProcessStopped
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** What must still be true before a run may say "complete" (D17), and photos that MediaStore is wrong about (D18). */
class EvidenceTest {
    /** Three photos are backed up, one of them twice on the phone; a fourth and fifth are new. */
    private fun world() = World().apply {
        repeat(3) { phone.put("DCIM/$it.jpg", "content $it") }
        phone.put("Pictures/twin.jpg", "content 0")
        assertTrue(backup().isComplete)
        connect()
        phone.put("DCIM/new.jpg", "new photo")
        phone.put("DCIM/newer.jpg", "a newer photo")
    }

    private val world = world()
    private val folder = "${World.BACKUP}/2023/11"

    private fun assertRepairs(world: World) {
        world.connect()
        assertTrue(world.backup().isComplete)
        val good = world.stored().values.map(::sha256).toSet()
        assertTrue(world.phone.entries.values.all { sha256(it.bytes) in good })
    }

    @Test
    fun `AC-59 a file that is gone, moved or changed before the final listing prevents a complete result`() {
        val changes = mapOf<String, (World, String) -> Unit>(
            "deleted" to { w, path -> w.disk.delete(path) },
            "moved" to { w, path -> w.disk.moveOnComputer(path, "${World.BACKUP}/Moved/x.jpg") },
            "resized" to { w, path -> w.disk.put(path, "other size, for certain".toByteArray()) },
        )
        for ((name, change) in changes) {
            // While the summary was open.
            world().let {
                val plan = it.plan()
                change(it, "$folder/1.jpg")
                it.connect()
                val result = it.copy(plan)
                assertEquals(name, StopReason.BACKUP_CHANGED, result.stopped)
                assertFalse(result.isComplete)
                assertEquals(2, result.copied)
                assertRepairs(it)
            }
            // During the copying: an old copy, and one that this run made.
            listOf("$folder/0.jpg", "$folder/new.jpg").forEach { path ->
                val w = world()
                val plan = w.plan()
                w.connect()
                w.phone.onRead = { if (it == "DCIM/newer.jpg" && path in w.disk.files()) change(w, path) }
                val result = w.copy(plan)
                assertEquals("$name $path", StopReason.BACKUP_CHANGED, result.stopped)
                w.phone.onRead = {}
                assertRepairs(w)
            }
        }
    }

    @Test
    fun `AC-59 the plan names a copy for every content it counts on, however it was recognised`() {
        world.phone.rename("DCIM/1.jpg", "DCIM/renamed.jpg")
        world.disk.put("${World.BACKUP}/Mine/two.jpg", "content x".toByteArray())
        world.phone.put("DCIM/x.jpg", "content x")
        val plan = world.plan()
        assertEquals(setOf("2023/11/0.jpg", "2023/11/1.jpg", "2023/11/2.jpg", "Mine/two.jpg"), plan.relied.keys)
        assertTrue(plan.relied.values.all { it == 9L })
        assertEquals(5, plan.alreadyBackedUp)
    }

    @Test
    fun `a photo that grew after the scan is looked for with its size on the drive`() {
        val plan = world.plan()
        world.phone.entries.values.single { it.item.path == "DCIM/newer.jpg" }.bytes = "a newer photo, edited".toByteArray()
        val result = world.copy(plan)
        assertEquals(null, result.stopped)
        assertTrue(result.isComplete)
    }

    @Test
    fun `AC-60 if another run used the drive since the scan, nothing is written`() {
        val changes = listOf<(World) -> Unit>(
            { World(it.disk, deviceId = "phone-2").apply { phone.put("a.jpg", "from another phone") }.backup() },
            { w -> w.runFiles().forEach(w.disk::delete) },
        )
        for (change in changes) {
            val w = world()
            val plan = w.plan()
            change(w)
            val before = w.disk.files().keys
            w.connect()
            val result = w.copy(plan)
            assertEquals(StopReason.BACKUP_CHANGED, result.stopped)
            assertFalse(result.isComplete)
            assertEquals(0, result.copied)
            assertEquals(0, w.drive.mutations)
            assertEquals(before, w.disk.files().keys)
            assertRepairs(w)
        }
    }

    @Test
    fun `AC-61 a final listing that fails, is cut off or cancelled is not a complete backup`() {
        val reasons = mapOf(
            Fault.Fail(DriveError.IO) to StopReason.DRIVE_FAULTY,
            Fault.Disappear to StopReason.DRIVE_GONE,
            Fault.DisappearAndReturn to StopReason.DRIVE_GONE,
            null to StopReason.CANCELLED,
        )
        for ((fault, reason) in reasons) {
            // The listing ends with isPresent(); after it, only the end of the index file is written. Cancelling is noticed between two folders, not after the last one.
            val listings = 4 // the backup, 2023, 2023/11, and the final isPresent()
            for (fromEnd in 0 until if (fault == null) 3 else listings) {
                val calls = world().let { it.copy(it.plan().apply { it.connect() }).also { r -> assertTrue(r.isComplete) }; it.drive.calls }
                val end = calls.indexOfLast { it.name == "isPresent" } + 1
                assertEquals(listOf("list", "list", "list", "isPresent"), calls.subList(end - listings, end).map { it.name })
                val at = end - fromEnd - if (fault == null) 1 else 0
                val w = world()
                val plan = w.plan()
                w.connect().noticesReturn = true
                w.drive.fault = {
                    if (it.number == at && fault == null) w.cancelled = fromEnd > 0
                    if (it.number == at) fault else null
                }
                val result = w.copy(plan)
                if (fault == null && fromEnd == 0) { // everything was listed before the user cancelled
                    assertTrue(result.isComplete)
                    continue
                }
                val expected = if (fault is Fault.Fail && fromEnd == 0) StopReason.DRIVE_GONE else reason
                assertEquals("$fault, $fromEnd from the end", expected, result.stopped)
                assertFalse(result.isComplete)
                assertEquals(2, result.copied)
                assertEquals(0, w.drive.openFiles)
                // After a disconnect the newest files are not trusted: the next scan reads them again.
                if (fault == Fault.Disappear || fault == Fault.DisappearAndReturn) {
                    assertEquals(setOf("2023/11/new.jpg", "2023/11/newer.jpg"), w.index().suspect)
                }
            }
        }
        // Folders that are listed as empty.
        listOf("", "/2023", "/2023/11").forEach { empty ->
            val w = world()
            val plan = w.plan()
            w.connect().listsAsEmpty = { it == World.BACKUP + empty }
            val result = w.copy(plan)
            assertFalse(result.isComplete)
            assertEquals(if (empty.isEmpty()) StopReason.DRIVE_FAULTY else StopReason.BACKUP_CHANGED, result.stopped)
        }
    }

    /** The end record is written after the final listing, so this is the last chance to notice a disconnect. */
    @Test
    fun `AC-61 a fault while the run is being closed is not a complete backup`() {
        val calls = world().let { it.copy(it.plan().apply { it.connect() }); it.drive.calls }
        val closing = calls.drop(calls.indexOfLast { it.name == "isPresent" } + 1)
        assertEquals(listOf("write", "sync", "close"), closing.map { it.name })
        assertTrue(closing.all { it.path.endsWith(".tsv") })
        val faults = mapOf(
            Fault.Fail(DriveError.IO) to StopReason.INDEX_NOT_SAVED, Fault.Fail(DriveError.FULL) to StopReason.DRIVE_FULL,
            Fault.FailAfter(DriveError.IO) to StopReason.INDEX_NOT_SAVED,
            Fault.Disappear to StopReason.DRIVE_GONE, Fault.DisappearAndReturn to StopReason.DRIVE_GONE,
        )
        for ((fault, reason) in faults) for (call in closing) {
            // Everything was synced before the file is closed, so nothing can be lost by a disconnect then.
            if (call.name == "close" && fault == Fault.DisappearAndReturn) continue
            val w = world()
            val plan = w.plan()
            w.connect().noticesReturn = true
            w.drive.fault = { if (it.number == call.number) fault else null }
            val result = w.copy(plan)
            assertEquals("$fault at $call", reason, result.stopped)
            assertFalse(result.isComplete)
            assertEquals(2, result.copied)
            assertEquals(0, w.drive.openFiles)
            if (call.name == "write" && fault !is Fault.FailAfter) {
                assertEquals("$fault at $call", setOf("2023/11/new.jpg", "2023/11/newer.jpg"), w.index().suspect)
            }
            assertRepairs(w)
        }
    }

    @Test
    fun `a run without jobs is not listed again`() {
        world.backup()
        world.phone.rename("DCIM/1.jpg", "DCIM/renamed.jpg")
        world.connect()
        val plan = world.plan()
        val before = world.drive.calls.size
        assertTrue(world.copy(plan).isComplete)
        assertEquals(1, world.drive.calls.drop(before).count { it.name == "list" }) // runs/
    }

    @Test
    fun `AC-66 with the clock set back, a new index file still sorts last`() {
        world.disk.put("${World.BACKUP}/.media-organiser/runs/99999999-999999-notes.tsv", ByteArray(0))
        val before = world.runFiles().filterNot { "notes" in it }.toSet()
        world.time -= 400L * 24 * 3600 * 1000
        world.disk.put("$folder/1.jpg", "edited on a computer".toByteArray())
        world.phone.put("Pictures/1.jpg", "edited on a computer")
        world.connect()
        assertTrue(world.backup().isComplete)
        val added = world.runFiles().filterNot { "notes" in it }.toSet() - before
        assertTrue(added.single() > before.max())
        assertEquals(sha256("edited on a computer".toByteArray()), world.index().files.getValue("2023/11/1.jpg").sha256)

        world.time -= 1_000_000
        world.phone.put("DCIM/again.jpg", "again")
        world.connect()
        assertTrue(world.backup().isComplete)
        assertTrue((world.runFiles().filterNot { "notes" in it }.toSet() - before - added).single() > added.single())
        world.connect()
        assertEquals(0, world.plan().jobs.size)
    }

    /** Found by RandomHistoryTest: the old record would otherwise describe the new file. */
    @Test
    fun `a path that the index knows is not used for another file, whose record could get lost`() {
        world.disk.delete("$folder/1.jpg")
        world.phone.remove("DCIM/1.jpg")
        world.phone.put("Pictures/1.jpg", "CONTENT 1") // the same name and size
        val plan = world.plan()
        fun isStored(text: String) = world.stored().values.any { String(it) == text }
        world.connect().fault = {
            if (it.name == "write" && it.path.endsWith(".tsv") && isStored("CONTENT 1")) Fault.StopProcess else null
        }
        assertThrows(ProcessStopped::class.java) { world.copy(plan) }
        assertTrue(isStored("CONTENT 1"))

        world.phone.put("DCIM/1.jpg", "content 1") // back on the phone, but no longer on the drive
        world.connect()
        assertTrue(world.backup().isComplete)
        assertTrue(isStored("content 1"))
    }

    @Test
    fun `AC-62 a photo edited without MediaStore's knowledge is copied again`() {
        world.backup()
        listOf("longer" to 1_700_000_000_000, "edited 1" to 1_700_000_001_999).forEach { (text, time) ->
            val entry = world.phone.entries.values.single { it.item.path == "DCIM/1.jpg" }
            entry.bytes = "$text ".toByteArray()
            world.phone.stamps["DCIM/1.jpg"] = Stamp(entry.bytes.size.toLong(), time)
            world.connect()
            val plan = world.plan()
            assertEquals(listOf("DCIM/1.jpg"), plan.jobs.map { it.source.path })
            assertTrue(world.copy(plan).isComplete)
            assertTrue(sha256(entry.bytes) in world.stored().values.map(::sha256))
            world.connect()
            assertEquals(0, world.plan().jobs.size)
        }
    }

    @Test
    fun `AC-63 a time that MediaStore has wrong costs one reading`() {
        world.backup()
        world.phone.stamps["DCIM/1.jpg"] = Stamp(9, 1_600_000_000_500)
        world.phone.opened.clear()
        world.connect()
        assertTrue(world.backup().isComplete)
        assertEquals(listOf("DCIM/1.jpg"), world.phone.opened)
        world.phone.opened.clear()
        world.connect()
        assertEquals(6, world.plan().alreadyBackedUp)
        assertEquals(emptyList<String>(), world.phone.opened)
        assertEquals(1_600_000_000L, world.index().sources.single { it.item.path == "DCIM/1.jpg" }.item.modifiedSeconds)
    }

    @Test
    fun `a photo that cannot be examined is an issue, and a time of zero is no time`() {
        world.phone.withoutStamp += "DCIM/1.jpg"
        world.phone.put("DCIM/undated.jpg", "undated".toByteArray(), modifiedSeconds = 0)
        val result = world.backup()
        assertEquals(listOf("DCIM/1.jpg"), result.plan.issues.map { it.path })
        assertFalse(result.isComplete)
        assertTrue("Undated/undated.jpg" in world.stored())
    }

    @Test
    fun `examining the phone can be cancelled and shows progress`() {
        repeat(250) { world.phone.put("DCIM/many/$it.jpg", "$it") }
        val progress = ArrayList<ScanProgress>()
        Planner(world.phone, world.drive, "phone-1", world.findings, world.memory).plan({ false }) { progress += it }
        val counts = progress.filterIsInstance<ScanProgress.Phone>().map { it.found }
        assertTrue("$counts", counts.takeLast(3) == listOf(0, 100, 200))
        world.connect()
        assertThrows(CancelledException::class.java) {
            Planner(world.phone, world.drive, "phone-1", world.findings, world.memory).plan({ world.cancelled }) {
                if (it == ScanProgress.Phone(100)) world.cancelled = true
            }
        }
    }
}
