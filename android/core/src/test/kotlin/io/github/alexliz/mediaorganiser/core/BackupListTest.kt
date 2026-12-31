package io.github.alexliz.mediaorganiser.core

import io.github.alexliz.mediaorganiser.core.fake.FakeDisk
import io.github.alexliz.mediaorganiser.core.fake.Fault
import io.github.alexliz.mediaorganiser.core.fake.ProcessStopped
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** A check has to notice that a part of the backup's own list is gone: the photos in it cannot be missed in another way. */
class BackupListTest {
    /** Two backups, so two run files. The second one holds new.jpg and newer.jpg. */
    private val world = World().apply {
        repeat(3) { phone.put("DCIM/$it.jpg", "content $it") }
        complete()
        phone.put("DCIM/new.jpg", "new photo")
        phone.put("DCIM/newer.jpg", "newer photo")
        complete()
    }
    private var told = 0

    private fun World.complete() {
        connect()
        val result = backup()
        assertTrue("${result.stopped}", result.isComplete)
    }

    private fun World.checked(cancel: Cancellation = Cancellation { false }): CheckReport {
        told = 0
        return BackupChecker(connect(), findings, memory, onProblem = { told++ }).check(cancel) { _, _ -> }
    }

    private fun World.lose(vararg names: String) = names.forEach { disk.delete("${World.BACKUP}/2023/11/$it") }

    private fun World.allSafe() = stored().values.map(::sha256).let { good -> phone.entries.values.all { sha256(it.bytes) in good } }

    private fun remembered() = world.memory.lists.values.single()

    private fun assertClean(report: CheckReport) {
        assertEquals(ListStatus.CONFIRMED, report.list)
        assertTrue(report.allMatch)
        assertEquals(0, told)
    }

    /** The rest is still read and reported, but nothing matches, and Home is told. */
    private fun assertIncomplete(report: CheckReport, checked: Int) {
        assertEquals(ListStatus.INCOMPLETE, report.list)
        assertEquals(checked, report.checked)
        assertNull(report.stopped)
        assertFalse(report.allMatch)
        assertTrue(report.hasProblems)
        assertFalse("no copy is bad", report.hasBadCopies)
        assertEquals(1, told)
    }

    /** What the screen advises. */
    private fun assertCleanAfterBackup() {
        world.complete()
        assertTrue(world.allSafe())
        assertClean(world.checked())
    }

    @Test
    fun `AC-78 the newest run file is gone, with its photos`() {
        assertClean(world.checked())
        world.disk.delete(world.runFiles().last())
        world.lose("new.jpg", "newer.jpg")
        assertIncomplete(world.checked(), checked = 3)
        assertIncomplete(world.checked(), checked = 3) // asking again proves nothing
        assertCleanAfterBackup()
    }

    @Test
    fun `AC-78 the newest run file is emptied or cut short anywhere`() {
        val run = world.runFiles().last()
        val whole = world.disk.files().getValue(run)
        for (length in whole.indices) {
            world.disk.put(run, whole.copyOf(length))
            val report = world.checked()
            assertEquals("$length", ListStatus.INCOMPLETE, report.list)
            assertFalse("$length", report.allMatch)
            assertEquals("$length", 1, told)
        }
        world.disk.put(run, ByteArray(0))
        world.lose("new.jpg", "newer.jpg")
        assertIncomplete(world.checked(), checked = 3)
        assertCleanAfterBackup()
    }

    @Test
    fun `AC-78 any single line is damaged`() {
        val run = world.runFiles().last()
        val whole = String(world.disk.files().getValue(run))
        val lines = whole.removeSuffix("\n").split('\n')
        assertEquals("two files, two sources and the end", 5, lines.size)
        lines.indices.forEach { bad ->
            world.disk.put(run, (lines.mapIndexed { i, line -> if (i == bad) "?" + line.drop(1) else line }.joinToString("\n") + "\n").toByteArray())
            assertIncomplete(world.checked(), checked = if (lines[bad].startsWith("F")) 4 else 5)
        }
        world.disk.put(run, whole.replaceFirst("F\t", "?\t").toByteArray())
        world.disk.loseContents("${World.BACKUP}/2023/11/new.jpg")
        assertCleanAfterBackup()
        assertEquals("damaged for good, but known", 1, remembered().sumOf { it.damagedLines })
        assertCleanAfterBackup()
    }

    @Test
    fun `AC-78 the same length with other contents is noticed`() {
        world.disk.loseContents(world.runFiles().last())
        assertEquals(ListStatus.INCOMPLETE, world.checked().list)
    }

    @Test
    fun `AC-78 other contents are noticed even if the length is the same and every line can be read`() {
        val run = world.runFiles().last()
        val lines = String(world.disk.files().getValue(run)).removeSuffix("\n").split('\n')
        world.disk.put(run, (lines.dropLast(1).reversed() + lines.last()).joinToString("\n", postfix = "\n").toByteArray())
        assertEquals(0, world.index().damagedLines)
        assertIncomplete(world.checked(), checked = 5)
    }

    @Test
    fun `AC-79 a list that is gone altogether is a lost list, not no list`() {
        val runs = world.runFiles().associateWith { world.disk.files().getValue(it) }
        runs.keys.forEach { world.disk.put(it, ByteArray(0)) }
        assertIncomplete(world.checked(), checked = 0)
        runs.keys.forEach(world.disk::delete)
        assertIncomplete(world.checked(), checked = 0)
        assertCleanAfterBackup()

        world.runFiles().forEach(world.disk::delete)
        world.memory.lists.clear()
        assertThrows(BackupException::class.java) { world.checked() }
    }

    @Test
    fun `AC-80 without a remembered state everything is read, but nothing matches`() {
        world.memory.lists.clear()
        val report = world.checked()
        assertEquals(ListStatus.UNKNOWN, report.list)
        assertEquals(5, report.checked)
        assertFalse(report.allMatch)
        assertFalse("nothing is known to be wrong", report.hasProblems)
        assertEquals(0, told)

        world.disk.loseContents("${World.BACKUP}/2023/11/1.jpg")
        assertEquals(listOf("2023/11/1.jpg"), world.checked().damaged)
        assertCleanAfterBackup()
    }

    @Test
    fun `AC-80 the state of another backup says nothing about this one`() {
        val other = World(FakeDisk(), world.phone)
        val ids = listOf(world, other).map { BackupFolder.readId(it.connect())!! }
        assertEquals(2, ids.toSet().size)
        other.connect()
        assertTrue(other.copier().run(other.plan(), other.cancel, other.progress).isComplete)
        other.memory.lists += world.memory.lists
        assertEquals(ListStatus.UNKNOWN, other.checked().list)
        other.complete()
        assertEquals(setOf(world.key, other.key), other.memory.lists.keys)
        assertClean(other.checked())
    }

    @Test
    fun `AC-81 run files of a second phone and of an interrupted run change nothing, unless a line is damaged`() {
        val second = World(world.disk, deviceId = "phone-2").apply { time += 60_000 }
        second.phone.put("DCIM/second.jpg", "second phone")
        second.complete()
        assertClean(world.checked())
        assertClean(second.checked())

        world.time = second.time + 60_000
        world.phone.put("DCIM/late.jpg", "late")
        world.phone.put("DCIM/later.jpg", "later")
        val before = remembered()
        world.connect().fault = { if (it.name == "createFile" && it.path.endsWith("/2.partial")) Fault.StopProcess else null }
        assertThrows(ProcessStopped::class.java) { world.backup() }
        assertEquals("only a complete result counts", before, remembered())
        val report = world.checked()
        assertEquals("with one file of the second phone and one of the interrupted run", 7, report.checked)
        assertClean(report)

        val run = world.runFiles().last()
        val bytes = world.disk.files().getValue(run)
        world.disk.put(run, bytes.copyOf(bytes.size - 5))
        assertEquals(ListStatus.INCOMPLETE, world.checked().list)
        assertEquals(ListStatus.INCOMPLETE, second.checked().list)
        world.disk.put(run, bytes)

        // Once a complete result rests on it, it is missed.
        assertCleanAfterBackup()
        world.disk.delete(run)
        assertEquals(ListStatus.INCOMPLETE, world.checked().list)
    }

    @Test
    fun `AC-82 the state is what was written, not what the drive has made of it`() {
        world.phone.put("DCIM/late.jpg", "late")
        val plan = world.apply { connect() }.plan()
        val result = world.copier().run(plan, world.cancel, world.progress)
        // Lost before the state is saved, as from a drive that only claims to have written it.
        val run = world.runFiles().last()
        val bytes = world.disk.files().getValue(run)
        assertEquals(RunFile(run.substringAfterLast('/'), bytes.size.toLong(), sha256(bytes), 0), result.written)
        world.disk.delete(run)
        world.lose("late.jpg")
        assertTrue(result.remember(world.memory).isComplete)
        assertIncomplete(world.checked(), checked = 5)
    }

    @Test
    fun `AC-82 after a fault at any call, the state is replaced, added to or left alone, as the result says`() {
        var incomplete = 0
        var replaced = 0
        var added = 0
        var number = 1
        do {
            val world = World().apply { phone.put("DCIM/a.jpg", "a"); complete(); phone.put("DCIM/b.jpg", "bb") }
            val before = world.memory.lists.values.single()
            var reached = false
            world.connect().fault = { if (it.number == number) Fault.Fail(DriveError.IO).also { reached = true } else null }
            val result = try {
                world.backup()
            } catch (_: DriveException) {
                null
            } catch (_: BackupException) {
                null
            }
            val after = world.memory.lists.values.single()
            if (result?.isComplete != true) incomplete++
            if (result?.stopped == null && result != null) {
                assertEquals("$number", result.plan.list + result.written!!, after)
                if (!result.isComplete) replaced++
            } else {
                assertEquals("$number", before + listOfNotNull(result?.written), after)
                if (result?.written != null) added++
            }
            // What is remembered is on the drive, closed normally.
            val onDrive = world.runFiles().associate { it.substringAfterLast('/') to world.disk.files().getValue(it) }
            after.forEach { file ->
                assertEquals("$number", file.sha256, sha256(onDrive.getValue(file.name)))
                assertTrue("$number", IndexLine.parse(String(onDrive.getValue(file.name)).trimEnd().lines().last()) is IndexLine.End)
            }
            number++
        } while (reached)
        assertTrue("$incomplete incomplete, $replaced of them replaced and $added added", incomplete > 20 && replaced > 3 && added > 0)
    }

    @Test
    fun `AC-82 a scan that finds nothing new is remembered too`() {
        val before = remembered()
        world.memory.lists.clear()
        world.connect()
        val result = world.backup()
        assertTrue(result.isComplete)
        assertNull("nothing had to be written", result.written)
        assertEquals("read or written, it is the same", before, remembered())
    }

    @Test
    fun `AC-83 a state that cannot be saved makes no later check more optimistic`() {
        world.phone.put("DCIM/late.jpg", "late")
        world.memory.full = true
        world.connect()
        assertTrue("the photos are on the drive", world.backup().isComplete)
        assertEquals(ListStatus.UNKNOWN, world.checked().list)

        world.memory.full = false
        assertCleanAfterBackup()
        val old = remembered()
        world.memory.stuck = true
        world.phone.put("DCIM/last.jpg", "last")
        world.connect()
        val result = world.backup()
        assertEquals(old, remembered())
        assertEquals("the old state would not miss the new run file", StopReason.LIST_NOT_REMEMBERED, result.stopped)
        assertFalse(result.isComplete)
    }

    @Test
    fun `AC-84 a scan does not use the state`() {
        world.disk.delete(world.runFiles().last())
        world.lose("new.jpg", "newer.jpg")
        world.connect()
        val plan = world.plan()
        assertEquals(listOf("DCIM/new.jpg", "DCIM/newer.jpg"), plan.jobs.map { it.source.path })
        world.memory.lists.clear()
        val without = world.apply { connect() }.plan()
        assertEquals(ListStatus.UNKNOWN to ListStatus.INCOMPLETE, without.listStatus to plan.listStatus)
        assertEquals(plan.copy(listStatus = ListStatus.UNKNOWN, scannedAtMillis = 0), without.copy(scannedAtMillis = 0))
    }

    @Test
    fun `AC-78 a stopped check never confirms, and tells about a lost list at once`() {
        world.disk.delete(world.runFiles().last())
        val report = world.checked { told > 0 }
        assertEquals(StopReason.CANCELLED, report.stopped)
        assertEquals(ListStatus.INCOMPLETE, report.list)
        assertEquals(1, told)
        assertNull("not compared yet", world.checked { true }.list)
        assertEquals(0, told)
    }

    /** A provider can answer "no such file" while the drive drops out. */
    @Test
    fun `a list is not called incomplete because the drive dropped out`() {
        world.disk.delete(world.runFiles().last())
        world.connect().isLeaving = true
        val report = BackupChecker(world.drive, world.findings, world.memory, onProblem = { told++ }).check({ false }) { _, _ -> }
        assertEquals(StopReason.DRIVE_GONE, report.stopped)
        assertNull(report.list)
        assertEquals(0, told)
    }

    /**
     * Someone puts another photo in the place of a copy on a computer, and a run records it there. Then the list has no
     * current record of the first photo any more, although its line is still there.
     */
    @Test
    fun `AC-86 a copy that was overwritten on a computer is told on every check, but is no problem`() {
        val second = World(world.disk, deviceId = "phone-2").apply { time += 60_000 }
        second.phone.put("DCIM/other.jpg", "quite another photo")
        world.disk.put("${World.BACKUP}/2023/11/1.jpg", "quite another photo".toByteArray())
        second.complete()
        world.phone.remove("DCIM/1.jpg")
        world.complete()
        repeat(2) {
            val report = world.checked()
            assertClean(report)
            assertEquals(listOf("2023/11/1.jpg"), report.overwritten)
            assertEquals(emptyList<String>(), report.missing)
        }
        val stopped = world.checked { world.drive.readToEnd.any { it.endsWith(".jpg") } }
        assertEquals(StopReason.CANCELLED, stopped.stopped)
        assertEquals("also if the check is stopped", listOf("2023/11/1.jpg"), stopped.overwritten)

        // The photo that is there now is another matter.
        world.disk.moveOnComputer("${World.BACKUP}/2023/11/1.jpg", "elsewhere.jpg")
        world.checked().let {
            assertEquals(listOf("2023/11/1.jpg"), it.missing)
            assertEquals(listOf("2023/11/1.jpg"), it.overwritten)
            assertFalse(it.allMatch)
            assertEquals(1, told)
        }
    }

    @Test
    fun `AC-86 an overwritten copy whose photo is still on the phone is copied again and no longer told`() {
        world.disk.put("${World.BACKUP}/2023/11/1.jpg", "quite another photo".toByteArray())
        world.phone.put("DCIM/other.jpg", "quite another photo")
        world.complete()
        val report = world.checked()
        assertClean(report)
        assertEquals(emptyList<String>(), report.overwritten)
        assertTrue(world.allSafe())
    }

    @Test
    fun `AC-86 copies that were renamed, swapped or edited on a computer and backed up again are no superseded ones`() {
        fun path(name: String) = "${World.BACKUP}/2023/11/$name"
        // All sizes differ: with the same size, D16 applies.
        val changes = mapOf<String, World.() -> Unit>(
            "renamed" to { disk.moveOnComputer(path("1.jpg"), path("holiday.jpg")) },
            "swapped" to {
                disk.moveOnComputer(path("1.jpg"), path("t.jpg"))
                disk.moveOnComputer(path("new.jpg"), path("1.jpg"))
                disk.moveOnComputer(path("t.jpg"), path("new.jpg"))
            },
            "renamed in a circle" to {
                disk.moveOnComputer(path("1.jpg"), path("t.jpg"))
                disk.moveOnComputer(path("newer.jpg"), path("1.jpg"))
                disk.moveOnComputer(path("new.jpg"), path("newer.jpg"))
                disk.moveOnComputer(path("t.jpg"), path("new.jpg"))
            },
            "edited" to { disk.put(path("1.jpg"), "content 1, edited".toByteArray()) },
            "replaced by another photo that is on the phone" to { disk.put(path("1.jpg"), "another photo".toByteArray()) },
        )
        changes.forEach { (what, change) ->
            val world = World().apply {
                repeat(3) { phone.put("DCIM/$it.jpg", "content $it") }
                phone.put("DCIM/new.jpg", "another photo")
                phone.put("DCIM/newer.jpg", "newer photo")
                complete()
                change()
                complete()
            }
            repeat(2) {
                val report = world.checked()
                assertEquals(what, emptyList<String>(), report.missing + report.damaged + report.unreadable)
                assertTrue(what, report.allMatch)
                assertEquals(what, 0, told)
                assertTrue(what, world.allSafe())
                world.complete()
            }
        }
    }

    /** new.jpg and newer.jpg are only on the drive, and the drive loses them. Nothing on the phone can show that. */
    private fun World.loseWhatIsNoLongerOnThePhone(spoil: World.(String) -> Unit) {
        phone.remove("DCIM/new.jpg")
        phone.remove("DCIM/newer.jpg")
        complete()
        lose("new.jpg", "newer.jpg")
        spoil(runFiles().last())
        connect()
    }

    private val spoils: Map<String, World.(String) -> Unit> = mapOf(
        "lost" to { disk.delete(it) },
        "emptied" to { disk.put(it, ByteArray(0)) },
        "damaged" to { run -> disk.put(run, String(disk.files().getValue(run)).replace("F\t", "?\t").toByteArray()) },
    )

    @Test
    fun `AC-88 a scan that comes before any check tells about a lost list, also with a complete result`() {
        spoils.forEach { (what, spoil) ->
            val world = World().apply {
                phone.put("DCIM/a.jpg", "a")
                complete()
                phone.put("DCIM/new.jpg", "new photo")
                phone.put("DCIM/newer.jpg", "newer photo")
                complete()
                loseWhatIsNoLongerOnThePhone(spoil)
            }
            val result = world.backup()
            assertEquals(what, ListStatus.INCOMPLETE, result.plan.listStatus)
            assertTrue(what, result.isComplete)
            assertClean(world.checked())
            world.connect()
            assertEquals("$what: told once", ListStatus.CONFIRMED, world.plan().listStatus)
        }
    }

    @Test
    fun `AC-89 a scan that is not followed by a complete result leaves the evidence`() {
        world.loseWhatIsNoLongerOnThePhone { disk.delete(it) }
        world.phone.put("DCIM/late.jpg", "late")
        val before = remembered()
        repeat(2) { assertEquals(ListStatus.INCOMPLETE, world.plan().listStatus) } // left at the summary
        val plan = world.plan()
        world.cancelled = true
        val stopped = world.copy(plan)
        assertEquals(StopReason.CANCELLED, stopped.stopped)
        assertThrows(CancelledException::class.java) { world.plan() }
        world.cancelled = false
        world.connect().fault = { if (it.name == "createFile" && it.path.endsWith(".partial") && "probe" !in it.path) Fault.StopProcess else null }
        assertThrows(ProcessStopped::class.java) { world.backup() }
        assertEquals("the old entries stay as they were", before + stopped.written!!, remembered())
        assertEquals(ListStatus.INCOMPLETE, world.checked().list)
        assertEquals(ListStatus.INCOMPLETE, world.apply { connect() }.plan().listStatus)
        assertCleanAfterBackup()
    }

    @Test
    fun `AC-90 no false warning for a new backup, a new phone or run files that another phone added`() {
        val fresh = World().apply { phone.put("DCIM/a.jpg", "a") }
        fresh.plan().let {
            assertEquals(ListStatus.UNKNOWN, it.listStatus)
            assertEquals("nothing to say anything about", emptyList<RunFile>(), it.list)
        }
        val second = World(world.disk, deviceId = "phone-2").apply { time += 60_000 }
        second.phone.put("DCIM/second.jpg", "second phone")
        second.plan().let {
            assertEquals(ListStatus.UNKNOWN, it.listStatus)
            assertEquals(2, it.list.size)
        }
        second.complete()
        world.connect()
        assertEquals(ListStatus.CONFIRMED, world.plan().listStatus)
    }

    @Test
    fun `a scan does not call a list incomplete because the drive dropped out`() {
        world.disk.delete(world.runFiles().last())
        world.connect().isLeaving = true
        assertEquals(DriveError.GONE, assertThrows(DriveException::class.java) { world.plan() }.error)
    }

    /** One photo that can never be read keeps every run incomplete, but the others are copied and reported as copied. */
    @Test
    fun `the run file of an incomplete run is missed too`() {
        world.phone.put("DCIM/late.jpg", "late")
        world.phone.put("DCIM/unreadable.jpg", "cannot be read")
        world.phone.unreadable += "DCIM/unreadable.jpg"
        world.connect()
        val result = world.backup()
        assertEquals("only one photo failed, and the user is told that the other one was copied", 1 to 1, result.copied to result.notBackedUp)
        assertEquals("the run was closed normally", null, result.stopped)
        world.disk.delete(world.runFiles().last())
        world.lose("late.jpg")
        assertFalse("late.jpg has no copy", world.allSafe())
        assertFalse("a match although a copied photo is gone", world.checked().allMatch)
    }

    /** macOS puts such a file next to each file that it copies or edits on exFAT or FAT. DriveListing ignores them. */
    @Test
    fun `a file that macOS adds next to a run file is no damaged list`() {
        val run = world.runFiles().last()
        world.disk.put(run.replaceAfterLast('/', "._" + run.substringAfterLast('/')), ByteArray(4096).also { it[1] = 5; it[2] = 22; it[3] = 7 })
        world.connect()
        assertEquals("scan", ListStatus.CONFIRMED, world.plan().listStatus)
        assertClean(world.checked())
    }

    /** The advice for an unconfirmed list has to lead to an end. */
    @Test
    fun `AC-92 with a photo that can never be read, one backup is enough for a check to match`() {
        world.memory.lists.clear()
        world.phone.put("DCIM/unreadable.jpg", "cannot be read")
        world.phone.unreadable += "DCIM/unreadable.jpg"
        assertEquals(ListStatus.UNKNOWN, world.checked().list)
        repeat(2) {
            world.connect()
            assertEquals(1, world.backup().notBackedUp)
            assertClean(world.checked())
        }
    }

    @Test
    fun `AC-92 a scan with nothing to copy is remembered too if files are unreadable or too large`() {
        // Two photos of the same size have to be compared, so they are read during the scan.
        val cases = mapOf<String, World.() -> Unit>(
            "unreadable" to { phone.put("DCIM/bad.jpg", "content X"); phone.unreadable += "DCIM/bad.jpg" },
            "too large" to { phone.put("DCIM/large.mp4", "x"); phone.stamps["DCIM/large.mp4"] = Stamp(1L shl 32, 1_700_000_000_000) },
        )
        cases.forEach { (what, prepare) ->
            world.prepare()
            world.memory.lists.clear()
            world.connect().refusesLarge = true
            val plan = world.plan()
            assertEquals(what, 0, plan.jobs.size)
            val result = world.copy(plan)
            assertFalse(what, result.isComplete)
            assertNull(what, result.stopped)
            assertEquals(what, plan.list, remembered())
            assertClean(world.checked())
        }
    }

    @Test
    fun `AC-91 the run file of a stopped run is missed too, whatever stopped it`() {
        val stops = mapOf<String, World.() -> Unit>(
            "cancelled" to { phone.onRead = { if (it.endsWith("later.jpg")) cancelled = true } },
            "drive full" to { drive.fault = { if (it.name == "write" && it.path.endsWith("/2.partial")) Fault.Fail(DriveError.FULL) else null } },
        )
        stops.forEach { (what, stop) ->
            val world = World().apply {
                phone.put("DCIM/a.jpg", "a")
                complete()
                phone.put("DCIM/late.jpg", "late")
                phone.put("DCIM/later.jpg", "later")
                connect()
                stop()
            }
            val old = world.memory.lists.values.single()
            val result = world.backup()
            world.phone.onRead = {}
            world.cancelled = false
            assertTrue(what, result.stopped != null)
            assertEquals(what, 1, result.copied)
            assertEquals(what, old + result.written!!, world.memory.lists.values.single())
            assertClean(world.checked())
            world.disk.delete(world.runFiles().last())
            world.lose("late.jpg")
            assertIncomplete(world.checked(), checked = 1)
        }
    }

    @Test
    fun `AC-91 a list that was lost earlier is still told after stopped runs`() {
        world.loseWhatIsNoLongerOnThePhone { disk.delete(it) }
        repeat(2) {
            world.phone.put("DCIM/late$it.jpg", "late $it")
            val plan = world.apply { connect() }.plan()
            world.phone.onRead = { world.cancelled = true }
            val result = world.copy(plan)
            world.cancelled = false
            world.phone.onRead = {}
            assertEquals(StopReason.CANCELLED, result.stopped)
            assertEquals(ListStatus.INCOMPLETE, result.plan.listStatus)
            assertIncomplete(world.checked(), checked = 3)
        }
        assertCleanAfterBackup()
    }

    @Test
    fun `AC-91 a stopped run does not make an unknown list known`() {
        world.memory.lists.clear()
        world.phone.put("DCIM/late.jpg", "late")
        val plan = world.apply { connect() }.plan()
        world.cancelled = true
        assertEquals(StopReason.CANCELLED, world.copy(plan).stopped)
        world.cancelled = false
        assertEquals(emptyMap<String, List<RunFile>>(), world.memory.lists)
        assertEquals(ListStatus.UNKNOWN, world.checked().list)
    }

    @Test
    fun `AC-91 a run without full access to the end adds its run file and replaces nothing`() {
        world.phone.put("DCIM/late.jpg", "late")
        val old = remembered()
        val run = world.apply { connect() }.plan().let { world.copier().run(it, world.cancel, world.progress) }
        run.copy(accessStillFull = false, plan = run.plan.copy(list = emptyList())).remember(world.memory)
        assertEquals(old + run.written!!, remembered())
    }

    @Test
    fun `AC-83 a stopped run whose run file cannot be noted says so`() {
        world.phone.put("DCIM/late.jpg", "late")
        val plan = world.apply { connect() }.plan()
        world.cancelled = true
        world.memory.stuck = true
        assertEquals(StopReason.LIST_NOT_REMEMBERED, world.copy(plan).stopped)
        world.cancelled = false
        world.memory.stuck = false
        world.memory.full = true
        world.phone.onRead = { world.cancelled = true }
        world.connect()
        assertEquals(StopReason.CANCELLED, world.backup().stopped)
        world.cancelled = false
        assertEquals("nothing is known any more", ListStatus.UNKNOWN, world.checked().list)
    }

    private fun World.addMacFile(path: String) =
        disk.put(path.replaceAfterLast('/', "._" + path.substringAfterLast('/')), ByteArray(4096) { 7 })

    @Test
    fun `AC-93 files that macOS adds cause no alarm in a scan, copy or check, and stay`() {
        world.runFiles().forEach { world.addMacFile(it) }
        world.addMacFile("${World.BACKUP}/2023/11/1.jpg")
        world.addMacFile("${World.BACKUP}/.media-organiser/backup.txt")
        world.addMacFile("${World.BACKUP}/.media-organiser/incoming/id.txt")
        world.phone.put("DCIM/late.jpg", "late")
        world.connect()
        val plan = world.plan()
        assertEquals(ListStatus.CONFIRMED, plan.listStatus)
        // Between the scan and Start, too.
        world.disk.put("${World.BACKUP}/.media-organiser/runs/._other.tsv", ByteArray(4096))
        world.disk.put("${World.BACKUP}/.media-organiser/runs/.DS_Store", ByteArray(10))
        assertTrue(world.copy(plan).isComplete)
        assertClean(world.checked())
        assertEquals(6, world.disk.files().keys.count { it.substringAfterLast('/').startsWith("._") })
        assertEquals(3, remembered().size)
        world.assertSafe()
    }

    @Test
    fun `AC-93 any other unexpected run file still counts`() {
        val run = world.runFiles().last()
        for (name in listOf("copy of a list.tsv", "_.tsv", ".list.tsv")) {
            val path = run.replaceAfterLast('/', name)
            world.disk.put(path, ByteArray(4096) { 7 })
            assertEquals(name, ListStatus.INCOMPLETE, world.checked().list)
            assertEquals(name, ListStatus.INCOMPLETE, world.apply { connect() }.plan().listStatus)
            world.disk.delete(path)
        }
        world.phone.put("DCIM/late.jpg", "late")
        val plan = world.apply { connect() }.plan()
        world.disk.put(run.replaceAfterLast('/', "copy of a list.tsv"), ByteArray(0))
        assertEquals(StopReason.BACKUP_CHANGED, world.copy(plan).stopped)
    }
}
