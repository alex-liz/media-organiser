package io.github.alexliz.mediaorganiser.core

import io.github.alexliz.mediaorganiser.core.fake.Fault
import io.github.alexliz.mediaorganiser.core.fake.ProcessStopped
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** What happens to copies that a check or a scan found bad (D16). */
class FindingsTest {
    private fun backedUp(count: Int = 4) = World().apply {
        repeat(count) { phone.put("DCIM/$it.jpg", "content $it") }
        assertTrue(backup().isComplete)
        connect()
    }

    private val world = backedUp()

    private fun path(n: Int) = "2023/11/$n.jpg"
    private fun World.damage(n: Int) = disk.loseContents("${World.BACKUP}/${path(n)}")
    private fun World.unreadable(vararg n: Int) {
        drive.fault = { call ->
            if (call.name == "read" && n.any { call.path == "${World.BACKUP}/${path(it)}" }) Fault.Fail(DriveError.IO) else null
        }
    }

    private fun World.hashes() = disk.files().mapValues { sha256(it.value) }

    private fun World.allSafe() = stored().values.map(::sha256).toSet().let { good ->
        phone.entries.values.all { sha256(it.bytes) in good }
    }

    /** Cuts off the end record, as if the last run had not closed. */
    private fun World.reopenLastRun() {
        val run = runFiles().last()
        disk.put(run, String(disk.files().getValue(run)).lines().dropLast(2).joinToString("\n", postfix = "\n").toByteArray())
    }

    @Test
    fun `AC-49 a damaged copy is replaced, left alone and listed from then on`() {
        world.damage(1)
        val bad = world.hashes().getValue("${World.BACKUP}/${path(1)}")
        assertEquals(listOf(path(1)), world.check().damaged)
        repeat(3) { round ->
            world.connect()
            val plan = world.plan()
            assertEquals(listOf(path(1)), plan.damaged)
            assertEquals(if (round == 0) 1 else 0, plan.jobs.size)
            assertTrue(world.copy(plan).isComplete)
            assertTrue(world.allSafe())
            assertEquals(bad, world.hashes().getValue("${World.BACKUP}/${path(1)}"))
            world.connect()
            val report = world.check()
            assertEquals("listed apart, because this check read the new copy", listOf(path(1)), report.replaced)
            assertTrue(report.allMatch)
        }
        assertEquals(1, world.index().findings.size)
        world.assertSafe()
    }

    @Test
    fun `AC-50 an unreadable copy is replaced, also when it can be read again`() {
        world.unreadable(2)
        assertEquals(listOf(path(2)), world.check().unreadable)
        world.connect()
        assertTrue(world.backup().isComplete)
        assertEquals(5, world.stored().size)
        world.connect()
        assertEquals(listOf(path(2)), world.check().replaced)
        assertEquals("a known bad copy is not read", false, world.drive.calls.any { it.name == "openRead" && it.path.endsWith(path(2)) })
    }

    @Test
    fun `a drive that was just pulled out causes no findings although it still seems to be there`() {
        val signs: Map<String, World.() -> Unit> = mapOf(
            "reading fails" to { unreadable(1) },
            "wrong contents" to { drive.corruptReadBack = { it.endsWith(path(1)) } },
        )
        signs.forEach { (sign, show) ->
            val world = backedUp()
            world.reopenLastRun()
            world.connect()
            world.show()
            world.drive.isLeaving = true
            val report = world.check()
            assertEquals(sign, StopReason.DRIVE_GONE, report.stopped)
            assertEquals(sign, emptyList<String>(), report.damaged + report.unreadable)
            assertEquals(sign, DriveError.GONE, assertThrows(DriveException::class.java) { world.plan() }.error)
            assertEquals(sign, emptyList<Finding>(), world.findings.all())
        }
    }

    /** A provider can answer "no such file", or a wrong size, while the drive drops out. That says nothing about the file. */
    @Test
    fun `AC-51 a file is not called missing or damaged because the drive dropped out while it was looked up`() {
        val changes = listOf<World.() -> Unit>(
            { disk.delete("${World.BACKUP}/${path(1)}") },
            { disk.put("${World.BACKUP}/${path(1)}", "another size".toByteArray()) },
        )
        for (change in changes) {
            val world = backedUp()
            change(world)
            world.drive.noticesReturn = true
            world.drive.fault = { if (it.name == "find" && it.path.endsWith(path(1))) Fault.DisappearAndReturn else null }
            val report = world.check()
            assertEquals(StopReason.DRIVE_GONE, report.stopped)
            assertEquals(emptyList<String>(), report.missing + report.damaged)
        }
    }

    @Test
    fun `AC-51 and AC-52 a check stopped at any call keeps what it found and changes nothing`() {
        val stops: List<Pair<String, (World) -> Fault?>> = listOf(
            "cancel" to { it.cancelled = true; null },
            "disconnect" to { Fault.Disappear },
            "drop-out" to { Fault.DisappearAndReturn },
            "process stop" to { Fault.StopProcess },
            "process stop after" to { Fault.StopProcessAfter },
        )
        for ((name, stop) in stops) {
            var number = 1
            while (true) {
                val world = backedUp().apply { listOf(0, 2).forEach { damage(it) } }
                val bad = listOf(0, 2).map(::path)
                val before = world.hashes()
                var reached = false
                world.drive.noticesReturn = true
                world.drive.fault = { if (it.number == number) stop(world).also { reached = true } else null }
                val report = try {
                    world.check()
                } catch (_: ProcessStopped) {
                    null
                } catch (_: DriveException) {
                    null // the check could not begin
                }
                val found = world.findings.all().map { it.path }
                val where = "$name at call $number, found $found"
                assertEquals(where, before, world.hashes())
                assertEquals(where, 0, world.drive.mutations)
                assertTrue("$where: only real damage", bad.containsAll(found))
                if (report != null) assertEquals(where, found, report.damaged + report.unreadable)
                if (!reached) assertEquals(bad, found)
                world.cancelled = false
                world.connect()
                val plan = world.plan()
                assertEquals(where, found, plan.damaged)
                assertEquals(where, found.size, plan.jobs.size)
                if (!reached) break
                number++
            }
            assertTrue("$name: $number", number > 25)
        }
    }

    @Test
    fun `AC-51 a disconnect during a scan of suspect files is not a finding either`() {
        for (fault in listOf(Fault.Disappear, Fault.DisappearAndReturn)) {
            var number = 1
            while (true) {
                val world = backedUp().apply { reopenLastRun() }
                var reached = false
                world.drive.noticesReturn = true
                world.drive.fault = { if (it.number == number) fault.also { reached = true } else null }
                val plan = try {
                    world.plan()
                } catch (_: DriveException) {
                    null
                }
                assertEquals("$fault at $number", emptyList<Finding>(), world.findings.all())
                assertEquals("$fault at $number", reached, plan == null)
                if (!reached) break
                number++
            }
        }
    }

    @Test
    fun `wrong contents from a drive that is going away are not a finding`() {
        world.damage(1)
        world.reopenLastRun()
        var read = false
        world.drive.fault = {
            if (it.name == "read" && it.path.endsWith(path(1))) read = true
            if (read && it.name == "isPresent") Fault.Disappear else null
        }
        assertEquals(DriveError.GONE, assertThrows(DriveException::class.java) { world.plan() }.error)
        assertEquals(emptyList<Finding>(), world.findings.all())
    }

    @Test
    fun `AC-53 a finding that cannot be saved stops the check or scan, and still counts in this process`() {
        world.damage(0)
        world.findings.full = true
        val report = world.check()
        assertEquals(StopReason.FINDING_NOT_SAVED, report.stopped)
        assertEquals(listOf(path(0)), report.damaged)
        assertFalse(report.allMatch)
        world.connect()
        assertEquals(listOf(path(0)), world.plan().damaged)

        val scanned = backedUp().apply { damage(0); reopenLastRun(); findings.full = true }
        assertThrows(FindingNotSaved::class.java) { scanned.plan() }
        scanned.connect()
        val plan = scanned.plan()
        assertEquals(listOf(path(0)), plan.damaged)
        assertEquals(1, plan.jobs.size)
    }

    @Test
    fun `AC-54 the drive tells other phones, and a lost record is written again`() {
        world.damage(1)
        world.check()
        world.connect()
        assertTrue(world.backup().isComplete)
        world.disk.delete("${World.BACKUP}/2023/11/1_1.jpg") // so that only the bad copy is left

        val second = World(world.disk, deviceId = "phone-2")
        second.phone.put("Pictures/same.jpg", "content 1")
        val plan = second.plan()
        assertEquals(listOf(path(1)), plan.damaged)
        assertEquals(1, plan.jobs.size)
        assertEquals("nothing new to record", emptyList<Finding>(), plan.findings)

        val withRecord = world.runFiles().single { "\nD\t" in "\n" + String(world.disk.files().getValue(it)) }
        val lines = String(world.disk.files().getValue(withRecord)).lines()
        world.disk.put(withRecord, lines.filterNot { it.startsWith("D\t") }.joinToString("\n").toByteArray())
        assertEquals(0, world.index().findings.size)
        world.connect()
        assertTrue(world.backup().isComplete)
        assertEquals(1, world.index().findings.size)
    }

    @Test
    fun `a run without jobs still records findings`() {
        world.damage(1)
        world.check()
        world.phone.remove("DCIM/1.jpg")
        world.connect()
        val plan = world.plan()
        assertEquals(0, plan.jobs.size + plan.links.size + plan.adopted.size)
        assertTrue(world.copy(plan).isComplete)
        assertEquals(setOf(path(1)), world.index().findings.map { it.path }.toSet())
    }

    @Test
    fun `AC-55 suspect files are confirmed once, or never recorded with their damaged content`() {
        world.reopenLastRun()
        world.damage(3)
        assertTrue(world.backup().isComplete)
        val recorded = world.index()
        world.stored().filterKeys { it != path(3) }.forEach { (path, bytes) ->
            assertEquals(sha256(bytes), recorded.files.getValue(path).sha256)
        }
        assertFalse(sha256(ByteArray(9)) in world.runFiles().joinToString { String(world.disk.files().getValue(it)) })
        assertEquals(emptySet<String>(), recorded.suspect)
        world.connect()
        assertEquals(0, world.plan().jobs.size)
        assertFalse(world.drive.calls.any { it.name == "openRead" && it.path.endsWith(".jpg") })
        world.connect()
        assertEquals("the original was copied again", listOf(path(3)), world.check().replaced)
    }

    @Test
    fun `AC-55 an unreadable suspect file is a finding too`() {
        world.reopenLastRun()
        world.unreadable(0)
        val plan = world.plan()
        assertEquals(listOf(path(0)), plan.damaged)
        assertEquals(listOf(path(0)), plan.findings.map { it.path })
        assertEquals(3, plan.adopted.size)
    }

    @Test
    fun `AC-57 files that someone added, edited or renamed are not called damaged`() {
        world.damage(1)
        world.check()
        world.connect()
        assertTrue(world.backup().isComplete)
        world.disk.moveOnComputer("${World.BACKUP}/${path(1)}", "${World.BACKUP}/2023/11/mine.jpg")
        world.disk.put("${World.BACKUP}/${path(2)}", "edited to another size".toByteArray())
        world.disk.put("${World.BACKUP}/Added/new.jpg", "just added".toByteArray())
        world.disk.put("${World.BACKUP}/Added/other.jpg", "not on the phone".toByteArray())
        world.phone.put("DCIM/new.jpg", "just added")
        world.connect()
        val plan = world.plan()
        assertEquals(emptyList<String>(), plan.damaged)
        assertEquals(listOf("Added/new.jpg"), plan.adopted.map { it.path })
        assertEquals(listOf("DCIM/2.jpg"), plan.jobs.map { it.source.path })
        assertTrue(world.copy(plan).isComplete)
        world.connect()
        assertEquals("replaced and renamed: nothing is missing", emptyList<String>(), world.check().missing)
    }

    @Test
    fun `AC-58 many unreadable copies do not stop every check or scan`() {
        val bad = intArrayOf(0, 1, 3, 4, 6, 7, 8)
        val checked = backedUp(10)
        var checks = 0
        while (true) {
            checked.connect()
            checked.unreadable(*bad)
            val report = checked.check()
            if (report.stopped == null) break
            assertEquals(StopReason.DRIVE_FAULTY, report.stopped)
            assertEquals(++checks * 3, checked.findings.all().size)
        }
        assertEquals(2, checks)

        val scanned = backedUp(10).apply { reopenLastRun() }
        var scans = 0
        while (true) {
            scanned.connect()
            scanned.unreadable(*bad)
            val plan = try { scanned.plan() } catch (_: DriveException) { null }
            if (plan != null) {
                assertEquals(bad.size, plan.jobs.size)
                break
            }
            assertEquals(++scans * 3, scanned.findings.all().size)
        }
        assertEquals(2, scans)
    }

    @Test
    fun `AC-64 a moved copy is missing only while no good copy is known`() {
        world.disk.moveOnComputer("${World.BACKUP}/${path(1)}", "${World.BACKUP}/Holiday/best.jpg")
        assertEquals("not scanned yet", listOf(path(1)), world.check().missing)
        world.connect()
        assertTrue(world.backup().isComplete)
        world.connect()
        assertTrue(world.check().allMatch)

        world.disk.loseContents("${World.BACKUP}/Holiday/best.jpg")
        world.connect()
        val report = world.check()
        assertEquals(listOf(path(1)), report.missing)
        assertEquals(listOf("Holiday/best.jpg"), report.damaged)
        assertNull(report.stopped)
    }

    /** Found by RandomHistoryTest: otherwise a finding could name an old record instead of the current one. */
    @Test
    fun `a scan does not go on without an index file that cannot be read`() {
        val run = world.runFiles().single()
        world.drive.fault = { if (it.name == "read" && it.path == run) Fault.Fail(DriveError.IO) else null }
        val message = assertThrows(BackupException::class.java) { world.plan() }.message!!
        assertTrue(message, run.substringAfterLast('/') in message)
        world.disk.delete(run) // as the message advises
        world.connect()
        assertEquals(4, world.plan().adopted.size)
    }
}
