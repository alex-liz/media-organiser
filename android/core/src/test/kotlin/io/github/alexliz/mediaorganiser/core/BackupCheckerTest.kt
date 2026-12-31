package io.github.alexliz.mediaorganiser.core

import io.github.alexliz.mediaorganiser.core.fake.Fault
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupCheckerTest {
    private val world = World().apply {
        repeat(5) { phone.put("DCIM/$it.jpg", "content $it") }
        backup()
        connect()
    }

    private fun check(cancel: Cancellation = Cancellation { false }) = BackupChecker(world.drive, world.findings, world.memory).check(cancel) { _, _ -> }
    private fun path(n: Int) = "${World.BACKUP}/2023/11/$n.jpg"

    @Test
    fun `an intact backup matches and nothing is changed`() {
        val before = world.disk.files().mapValues { sha256(it.value) }
        val report = check()
        assertTrue(report.allMatch)
        assertEquals(5, report.checked)
        assertEquals(0, world.drive.mutations)
        assertEquals(before, world.disk.files().mapValues { sha256(it.value) })
    }

    @Test
    fun `AC-41 altered, missing and unreadable files are listed`() {
        world.disk.loseContents(path(0))
        world.disk.put(path(1), "short".toByteArray())
        world.disk.delete(path(2))
        world.drive.fault = { if (it.name == "read" && it.path == path(3)) Fault.Fail(DriveError.IO) else null }
        val report = check()
        assertEquals(listOf("2023/11/0.jpg", "2023/11/1.jpg"), report.damaged)
        assertEquals(listOf("2023/11/2.jpg"), report.missing)
        assertEquals(listOf("2023/11/3.jpg"), report.unreadable)
        assertEquals(3, report.checked)
        assertFalse(report.allMatch)
    }

    @Test
    fun `a stopped check never matches`() {
        assertEquals(StopReason.CANCELLED, check { true }.stopped)
        world.connect()
        check()
        val calls = world.drive.calls.size
        for (n in 1..calls) {
            world.connect().fault = { if (it.number == n) Fault.Disappear else null }
            val stopped = try {
                check().stopped
            } catch (e: DriveException) {
                assertEquals(DriveError.GONE, e.error)
                StopReason.DRIVE_GONE
            }
            assertEquals("call $n", StopReason.DRIVE_GONE, stopped)
        }
        world.connect().fault = { if (it.name == "read" && it.path.endsWith(".jpg")) Fault.Fail(DriveError.IO) else null }
        assertEquals(StopReason.DRIVE_FAULTY, check().stopped)
        assertFalse(check().allMatch)
    }

    @Test
    fun `an index file that cannot be read is reported, not left out`() {
        world.phone.put("DCIM/new.jpg", "new")
        world.backup()
        world.connect().fault = { if (it.name == "read" && it.path == world.runFiles()[0]) Fault.Fail(DriveError.IO) else null }
        val message = assertThrows(BackupException::class.java) { check() }.message!!
        assertTrue(message, world.runFiles()[0].removePrefix("${World.BACKUP}/") in message)
    }

    @Test
    fun `without an index there is nothing to check`() {
        world.runFiles().forEach(world.disk::delete)
        world.memory.lists.clear() // with a remembered list this is a lost list: see BackupListTest
        assertThrows(BackupException::class.java) { check() }
    }

    private fun name(n: Int) = "2023/11/$n.jpg"
    private val newCopy = "2023/11/1_1.jpg"

    /** 1.jpg is known to be bad, and its photo was copied again. */
    private fun replaceCopy() {
        world.disk.loseContents(path(1))
        assertEquals(listOf(name(1)), check().damaged)
        world.connect()
        assertTrue(world.backup().isComplete)
        world.connect()
    }

    private fun wasRead(name: String) = "${World.BACKUP}/$name" in world.drive.readToEnd

    @Test
    fun `AC-71 a known bad copy is no problem once this check has read a good one`() {
        replaceCopy()
        val report = check()
        assertTrue(report.allMatch)
        assertFalse(report.hasProblems)
        assertEquals(listOf(name(1)), report.replaced)
        assertEquals("only what was read", 5, report.checked)
        assertEquals(5, world.drive.readToEnd.count { it.endsWith(".jpg") })
        assertFalse(wasRead(name(1)))

        // The same if the good copy comes first.
        world.disk.moveOnComputer("${World.BACKUP}/$newCopy", "${World.BACKUP}/2023/01/first.jpg")
        world.connect()
        assertTrue(world.backup().isComplete)
        world.connect()
        val second = check()
        assertTrue(second.allMatch)
        assertEquals(listOf(name(1)), second.replaced)
        assertEquals(5, second.checked)
    }

    @Test
    fun `AC-72 a good copy that is only in the index replaces nothing`() {
        val spoil = mapOf<String, () -> Unit>(
            "damaged" to { world.disk.loseContents("${World.BACKUP}/$newCopy") },
            "resized" to { world.disk.put("${World.BACKUP}/$newCopy", "short".toByteArray()) },
            "missing" to { world.disk.delete("${World.BACKUP}/$newCopy") },
        )
        replaceCopy()
        val good = world.disk.files().getValue("${World.BACKUP}/$newCopy")
        world.drive.fault = { if (it.name == "read" && it.path.endsWith(newCopy)) Fault.Fail(DriveError.IO) else null }
        val findings = world.findings.stored.toList()
        fun verify(what: String) {
            val report = check()
            assertEquals(what, emptyList<String>(), report.replaced)
            assertTrue(what, name(1) in report.damaged)
            assertTrue(what, newCopy in report.damaged + report.missing + report.unreadable)
            assertFalse(what, report.allMatch)
            world.findings.stored.retainAll(findings.toSet())
            world.disk.put("${World.BACKUP}/$newCopy", good)
            world.connect()
        }
        verify("unreadable")
        spoil.forEach { (what, action) ->
            action()
            verify(what)
        }
        assertTrue(check().allMatch)
    }

    @Test
    fun `AC-73 new damage is a problem even if this check read a good copy`() {
        // Two good copies of the same photo, both in the index.
        val bytes = world.disk.files().getValue(path(1))
        world.disk.moveOnComputer(path(1), "${World.BACKUP}/Holiday/best.jpg")
        world.connect()
        assertTrue(world.backup().isComplete)
        world.disk.put(path(1), bytes)
        world.connect()
        assertEquals(6, check().checked)

        listOf(name(1), "Holiday/best.jpg").forEach { bad ->
            world.disk.loseContents("${World.BACKUP}/$bad")
            world.connect()
            val report = check()
            assertEquals(listOf(bad), report.damaged)
            assertEquals(emptyList<String>(), report.replaced)
            assertTrue(report.hasProblems)
            assertFalse(report.allMatch)
            world.connect()
            assertEquals("known by now", listOf(bad), check().replaced)
            world.disk.put("${World.BACKUP}/$bad", bytes)
            world.findings.stored.clear()
        }
        world.connect().fault = { if (it.name == "read" && it.path == path(1)) Fault.Fail(DriveError.IO) else null }
        val report = check()
        assertEquals(listOf(name(1)), report.unreadable)
        assertEquals(emptyList<String>(), report.replaced)
        assertFalse(report.allMatch)
    }

    @Test
    fun `AC-74 a check that is stopped before it has read the good copy does not call the bad one replaced`() {
        replaceCopy()
        check()
        val calls = world.drive.calls.size
        var before = 0
        var after = 0
        for (fault in listOf(null, Fault.Disappear)) for (n in 1..calls) {
            world.connect()
            var cancelled = false
            world.drive.fault = { if (it.number == n) fault.also { cancelled = true } else null }
            val checker = BackupChecker(world.drive, world.findings, world.memory)
            fun verify(report: CheckReport) {
                if (wasRead(newCopy)) return
                assertEquals("$fault at $n", emptyList<String>(), report.replaced)
            }
            val report = try {
                checker.check({ cancelled && fault == null }) { _, _ -> verify(checker.snapshot(StopReason.DRIVE_NOT_RESPONDING)) }
            } catch (_: DriveException) {
                continue // it could not begin
            }
            verify(report)
            assertFalse("$fault at $n", report.stopped != null && report.allMatch)
            assertFalse("never both", name(1) in report.replaced && name(1) in report.damaged)
            if (report.stopped != null) if (report.replaced.isEmpty()) before++ else after++
        }
        assertTrue("$before before, $after after", before > 10 && after > 10)
    }

    @Test
    fun `AC-75 missing and resized files are told at once, known bad ones are not`() {
        var told = 0
        fun run() = BackupChecker(world.connect(), world.findings, world.memory, onProblem = { told++ }).check({ false }) { _, _ -> }
        replaceCopy()
        run()
        assertEquals(0, told)
        world.disk.put(path(0), "short".toByteArray())
        world.disk.delete(path(2))
        assertEquals(listOf(name(2)), run().missing)
        assertEquals(2, told)
    }

    @Test
    fun `AC-77 the messages about the app's own files say how to find them`() {
        fun verify(message: String) = listOf("hidden folder", "Finder", "Cmd+Shift+.").forEach { assertTrue(message, it in message) }
        world.drive.fault = { if (it.name == "read" && it.path == world.runFiles()[0]) Fault.Fail(DriveError.IO) else null }
        verify(assertThrows(BackupException::class.java) { check() }.message!!)
        world.disk.put("${World.BACKUP}/.media-organiser/backup.txt", "garbage".toByteArray())
        verify(assertThrows(BackupException::class.java) { BackupFolder.readId(world.connect()) }.message!!)
    }

    /** Whoever reads "match" may delete originals. The app knows that a line is damaged, so it must not stay silent. */
    @Test
    fun `a check does not end with a match if it cannot read a line of the backup's own list`() {
        val run = world.runFiles().single()
        val lines = String(world.disk.files().getValue(run)).split('\n')
        val broken = lines.map { if (it.startsWith("F\t${name(1)}\t")) it.dropLast(1) + "?" else it }
        assertEquals(1, lines.zip(broken).count { (a, b) -> a != b })
        world.disk.put(run, broken.joinToString("\n").toByteArray())
        world.disk.loseContents(path(1))
        world.connect()
        assertFalse("1.jpg is damaged, and the check says that everything matches", check().allMatch)
    }

    /** Section 9, rule 6: the next check can call it replaced. Otherwise the advice on screen never comes to an end. */
    @Test
    fun `a copy with another size is no problem any more once its photo was copied again`() {
        world.disk.put(path(1), "short".toByteArray())
        assertEquals(listOf(name(1)), check().damaged)
        world.connect()
        assertTrue(world.backup().isComplete)
        world.connect()
        val report = check()
        assertTrue("the good copy was read", wasRead(newCopy))
        assertEquals(emptyList<String>(), report.damaged)
        assertTrue(report.allMatch)
    }

    @Test
    fun `AC-85 a copy with another size is replaced only by a copy that this check has read, in either order`() {
        fun run() = BackupChecker(world.connect(), world.findings, world.memory, onProblem = { told++ }).let { checker ->
            told = 0
            checker.check({ false }) { _, _ ->
                val soFar = checker.snapshot(StopReason.DRIVE_NOT_RESPONDING)
                if (name(1) in soFar.replaced) assertTrue(world.drive.readToEnd.any { it.endsWith("1_1.jpg") || it.endsWith("first.jpg") })
            }
        }
        world.disk.put(path(1), "short".toByteArray())
        assertEquals(listOf(name(1)), run().damaged)
        assertEquals("its group ended without a good copy", 1, told)
        assertEquals("AC-57: no finding", emptyList<Finding>(), world.findings.all())
        world.connect()
        assertTrue(world.backup().isComplete)
        fun verifyReplaced() = run().let {
            assertTrue(it.allMatch)
            assertEquals(listOf(name(1)), it.replaced)
            assertEquals("only what was read", 5, it.checked)
            assertEquals(0, told)
            assertEquals(emptyList<Finding>(), world.findings.all())
        }
        verifyReplaced()

        // Without the good copy it is a problem again.
        val good = world.disk.files().getValue("${World.BACKUP}/$newCopy")
        world.disk.delete("${World.BACKUP}/$newCopy")
        run().let {
            assertEquals(listOf(name(1)), it.damaged)
            assertEquals(listOf(newCopy), it.missing)
            assertEquals(emptyList<String>(), it.replaced)
            assertEquals(1, told)
        }
        world.disk.put("${World.BACKUP}/$newCopy", good)

        world.disk.moveOnComputer("${World.BACKUP}/$newCopy", "${World.BACKUP}/2023/01/first.jpg")
        world.connect()
        assertTrue(world.backup().isComplete)
        verifyReplaced()
    }

    private var told = 0

    @Test
    fun `AC-85 a check that stops before the good copy was read lists a copy with another size as damaged`() {
        world.disk.put(path(1), "short".toByteArray())
        world.connect()
        assertTrue(world.backup().isComplete)
        world.connect().fault = { if (it.name == "openRead" && it.path.endsWith(newCopy)) Fault.Disappear else null }
        val report = check()
        assertEquals(StopReason.DRIVE_GONE, report.stopped)
        assertEquals(listOf(name(1)), report.damaged)
        assertEquals(emptyList<String>(), report.replaced)
        assertTrue("so the PROBLEMS mark is set", report.hasProblems)
    }
}
