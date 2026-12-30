package io.github.alexliz.mediaorganiser.core

import io.github.alexliz.mediaorganiser.core.fake.FakeDrive
import io.github.alexliz.mediaorganiser.core.fake.Fault
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PlannerTest {
    private val world = World()
    private val phone = world.phone
    private val big = 1L shl 32

    private fun sources(plan: BackupPlan) = plan.jobs.map { it.source.path }

    @Test
    fun `new files with unique sizes are not read`() {
        phone.put("DCIM/a.jpg", "a")
        phone.put("DCIM/b.jpg", "bb")
        val plan = world.plan()
        assertEquals(listOf("DCIM/a.jpg", "DCIM/b.jpg"), sources(plan))
        assertTrue(plan.jobs.all { it.sha256 == null })
        assertEquals(emptyList<String>(), phone.opened)
        assertEquals(2 * 4096L + (64L shl 20), plan.bytesNeeded)
        assertEquals(emptyMap<String, ByteArray>(), world.stored())
        assertEquals(emptyList<String>(), world.incoming())
        world.assertSafe()
    }

    @Test
    fun `AC-29 identical files form one job with a deterministic source`() {
        phone.put("Pictures/copy.jpg", "same".toByteArray(), modifiedSeconds = 1)
        phone.put("DCIM/Camera/IMG_20240315.jpg", "same".toByteArray(), modifiedSeconds = 9)
        phone.put("DCIM/Camera/longer/IMG_20240315.jpg", "same".toByteArray(), modifiedSeconds = 9)
        phone.put("DCIM/IMG_20240316.jpg", "same".toByteArray(), modifiedSeconds = 10)
        phone.put("DCIM/other.jpg", "diff")
        val plan = world.plan()
        assertEquals(listOf("DCIM/Camera/IMG_20240315.jpg", "DCIM/other.jpg"), sources(plan))
        assertEquals(4, plan.jobs[0].items.size)
        assertEquals(5, plan.newItems)
    }

    @Test
    fun `empty files are listed and never matched, and a wrong zero size is corrected`() {
        phone.put("DCIM/e1.jpg", "")
        phone.put("DCIM/e2.jpg", "")
        phone.put("DCIM/late.jpg", "content".toByteArray(), listedSize = 0)
        phone.put("DCIM/shrunk1.jpg", ByteArray(0), listedSize = 3)
        phone.put("DCIM/shrunk2.jpg", ByteArray(0), listedSize = 3)
        val plan = world.plan()
        assertEquals(4, plan.empty.size)
        assertEquals(listOf("DCIM/late.jpg"), sources(plan))
        assertEquals(7, plan.jobs[0].source.size)
    }

    @Test
    fun `AC-27 an unchanged phone is recognised without reading it`() {
        repeat(5) { phone.put("DCIM/$it.jpg", "content") }
        phone.put("DCIM/x.jpg", "x")
        assertTrue(world.backup().isComplete)
        phone.opened.clear()
        world.connect()
        val plan = world.plan()
        assertEquals(0, plan.jobs.size + plan.links.size + plan.adopted.size)
        assertEquals(6, plan.alreadyBackedUp)
        assertEquals(emptyList<String>(), phone.opened)
        assertFalse(world.drive.calls.any { it.name == "openRead" && it.path.endsWith(".jpg") })
    }

    @Test
    fun `AC-28 renamed files are links, edited files are new even with the same size and time`() {
        phone.put("DCIM/a.jpg", "one")
        phone.put("DCIM/b.jpg", "two")
        world.backup()
        phone.rename("DCIM/a.jpg", "DCIM/renamed.jpg")
        phone.put("DCIM/b.jpg", "TWO")
        val plan = world.plan()
        assertEquals(listOf("DCIM/renamed.jpg"), plan.links.map { it.item.path })
        assertEquals(listOf("DCIM/b.jpg"), sources(plan))
        assertEquals(1, plan.alreadyBackedUp)
    }

    @Test
    fun `AC-30 and AC-31 files without a record are found by content where they are`() {
        phone.put("DCIM/a.jpg", "one")
        phone.put("DCIM/b.jpg", "two")
        world.backup()
        world.runFiles().forEach(world.disk::delete)
        world.disk.moveOnComputer("${World.BACKUP}/2023/11/a.jpg", "${World.BACKUP}/Holiday/best.jpg")
        world.disk.put("${World.BACKUP}/mine.txt", "abc".toByteArray())
        world.connect()
        val plan = world.plan()
        assertEquals(0, plan.jobs.size)
        assertEquals(setOf("Holiday/best.jpg", "2023/11/b.jpg"), plan.adopted.map { it.path }.toSet())
        assertEquals(2, plan.links.size)
        val reads = world.drive.calls.filter { it.name == "openRead" && "/.media" !in it.path }.map { it.path }
        assertEquals(reads.distinct(), reads)
    }

    @Test
    fun `AC-33 a listing that wrongly appears empty fails the scan`() {
        phone.put("DCIM/IMG_20240315.jpg", "one")
        phone.put("DCIM/b.jpg", "two")
        world.backup()
        listOf("", "/2024", "/2024/03", "/2023/11").forEach { folder ->
            world.connect().listsAsEmpty = { it == World.BACKUP + folder }
            assertEquals(folder, DriveError.IO, assertThrows(DriveException::class.java) { world.plan() }.error)
        }
        // A folder that was really deleted is not an error.
        world.connect()
        world.disk.delete("${World.BACKUP}/2024/03/IMG_20240315.jpg")
        assertEquals(1, world.plan().jobs.size)
    }

    @Test
    fun `AC-32 another phone shares files and keeps its own records`() {
        phone.put("DCIM/a.jpg", "one")
        world.backup()
        val second = World(world.disk, deviceId = "phone-2")
        second.phone.put("DCIM/a.jpg", "one")
        second.phone.put("DCIM/b.jpg", "other")
        assertEquals(1, second.plan().links.size)
        assertTrue(second.backup().isComplete)
        assertEquals(setOf("phone-1", "phone-2"), world.index().sources.map { it.deviceId }.toSet())
        phone.opened.clear()
        assertEquals(1, world.plan().alreadyBackedUp)
        assertEquals(emptyList<String>(), phone.opened)
    }

    @Test
    fun `AC-45 damaged files of an unclosed run are found, reported and copied again`() {
        phone.put("DCIM/a.jpg", "one")
        phone.put("DCIM/b.jpg", "two!")
        world.backup()
        world.runFiles().single().let { run ->
            val text = String(world.disk.files().getValue(run))
            world.disk.put(run, text.lines().dropLast(2).joinToString("\n", postfix = "\n").toByteArray())
        }
        world.disk.loseContents("${World.BACKUP}/2023/11/a.jpg")
        world.connect()
        val plan = world.plan()
        assertEquals(listOf("2023/11/a.jpg"), plan.damaged)
        assertEquals(listOf("DCIM/a.jpg"), sources(plan))
        assertEquals(1, plan.alreadyBackedUp)
        val result = world.copy(plan)
        assertTrue(result.isComplete)
        assertEquals("one", String(world.stored().getValue("2023/11/a_1.jpg")))
        assertTrue(world.stored().getValue("2023/11/a.jpg").all { it == 0.toByte() })
        assertEquals("still listed, but copied only once", listOf("2023/11/a.jpg"), world.plan().damaged)
        assertEquals(0, world.plan().jobs.size)
        world.assertSafe()
    }

    @Test
    fun `AC-45 a truncated file of an unclosed run is reported too`() {
        phone.put("DCIM/a.jpg", "one")
        world.backup()
        val run = world.runFiles().single()
        world.disk.put(run, world.disk.files().getValue(run) + "garbage\u0000".toByteArray())
        world.disk.put("${World.BACKUP}/2023/11/a.jpg", ByteArray(0))
        val plan = world.plan()
        assertEquals(listOf("2023/11/a.jpg"), plan.damaged)
        assertEquals(1, plan.jobs.size)
    }

    @Test
    fun `AC-23 files that cannot fit the format are set aside`() {
        phone.put("DCIM/big.mp4", ByteArray(1), listedSize = big)
        phone.put("DCIM/big2.mp4", ByteArray(1), listedSize = big)
        phone.put("DCIM/almost.mp4", ByteArray(1), listedSize = big - 1)
        phone.entries.values.forEach { phone.stamps[it.item.path] = Stamp(it.item.size, 1_700_000_000_000) }
        world.drive.refusesLarge = true
        val plan = world.plan()
        assertEquals(2, plan.tooLarge.size)
        assertEquals(listOf("DCIM/almost.mp4"), sources(plan))
        assertEquals(emptyList<String>(), phone.opened)
    }

    @Test
    fun `AC-17 space is rounded up to blocks and compared`() {
        phone.put("DCIM/a.jpg", ByteArray(5000))
        val needed = 8192 + (64L shl 20)
        world.disk.freeBytes = needed
        assertTrue(world.plan().fits)
        world.disk.freeBytes = needed - 1
        val plan = world.plan()
        assertFalse(plan.fits)
        assertEquals(needed, plan.bytesNeeded)
        assertEquals(needed - 1, plan.space.freeBytes)
    }

    @Test
    fun `AC-16 a drive that refuses the probe is read-only`() {
        phone.put("DCIM/a.jpg", "a")
        world.drive.fault = { if (it.name == "createFile") Fault.Fail(DriveError.IO) else null }
        assertEquals(DriveError.READ_ONLY, assertThrows(DriveException::class.java) { world.plan() }.error)
    }

    @Test
    fun `unreadable phone files are issues, and drive errors are limited`() {
        phone.put("DCIM/a.jpg", "one")
        phone.put("DCIM/b.jpg", "two")
        phone.unreadable += "DCIM/a.jpg"
        val plan = world.plan()
        assertEquals(listOf("DCIM/a.jpg"), plan.issues.map { it.path })
        assertEquals(listOf("DCIM/b.jpg"), sources(plan))

        phone.unreadable.clear()
        repeat(3) { world.disk.put("${World.BACKUP}/$it.jpg", "$it$it$it".toByteArray()) }
        world.drive.fault = { if (it.name == "read" && it.path.endsWith(".jpg")) Fault.Fail(DriveError.IO) else null }
        assertThrows(DriveException::class.java) { world.plan() }
        world.disk.delete("${World.BACKUP}/2.jpg")
        assertEquals(2, world.plan().damaged.size)
    }

    @Test
    fun `a missing or different backup is not scanned or written to`() {
        phone.put("DCIM/a.jpg", "a")
        world.disk.delete("${World.BACKUP}/.media-organiser/backup.txt")
        assertThrows(BackupException::class.java) { world.plan() }
        assertEquals(0, world.drive.mutations)
    }

    @Test
    fun `a scan fails whenever the drive disappears, and can be cancelled`() {
        repeat(3) { phone.put("DCIM/$it.jpg", "$it") }
        world.backup()
        world.runFiles().forEach(world.disk::delete)
        world.connect().also { world.plan() }
        val calls = world.drive.calls.size
        for (n in 1..calls) {
            world.connect().fault = { if (it.number == n) Fault.Disappear else null }
            assertEquals("call $n", DriveError.GONE, assertThrows(DriveException::class.java) { world.plan() }.error)
        }
        world.connect()
        world.cancelled = true
        assertThrows(CancelledException::class.java) { world.plan() }
        assertEquals(0, FakeDrive(world.disk).openFiles)
    }
}
