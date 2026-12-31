package io.github.alexliz.mediaorganiser.core

import io.github.alexliz.mediaorganiser.core.fake.FakeDisk
import io.github.alexliz.mediaorganiser.core.fake.FakeDrive
import io.github.alexliz.mediaorganiser.core.fake.Fault
import io.github.alexliz.mediaorganiser.core.fake.ProcessStopped
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** What a run showed as copied is noted on the phone until a later run has settled it. */
class NotedCopiesTest {
    private val world = World().apply {
        phone.put("DCIM/a.jpg", "a")
        assertTrue(backup().isComplete)
    }

    private fun noted() = world.memory.copies(world.key).files.map { it.path }
    private fun checked() = world.apply { connect() }.check()
    private fun path(name: String) = "${World.BACKUP}/2023/11/$name"

    /** Copies late.jpg, and loses the drive during later.jpg. */
    private fun disconnectAfterOne(): BackupResult {
        world.phone.put("DCIM/late.jpg", "late")
        world.phone.put("DCIM/later.jpg", "later")
        val plan = world.apply { connect() }.plan()
        world.drive.fault = { if (it.name == "write" && it.path.endsWith("2.partial")) Fault.Disappear else null }
        return world.copy(plan).also { assertEquals(StopReason.DRIVE_GONE to 1, it.stopped to it.copied) }
    }

    /** What a sudden disconnect can do to everything that was written last. */
    private fun loseRun(vararg copies: String) {
        world.disk.delete(world.runFiles().last())
        copies.forEach { world.disk.delete(path(it)) }
    }

    @Test
    fun `AC-96 a check and a scan tell that a copy of a disconnected run is lost, until a backup was complete`() {
        disconnectAfterOne()
        assertEquals(listOf("2023/11/late.jpg"), noted())
        loseRun("late.jpg")
        world.phone.remove("DCIM/late.jpg")
        checked().let { assertTrue(it.list == ListStatus.INCOMPLETE && !it.allMatch) }
        world.connect()
        val result = world.backup()
        assertEquals(ListStatus.INCOMPLETE, result.plan.listStatus)
        assertTrue(result.isComplete)
        assertEquals(emptyList<String>(), noted())
        assertTrue(checked().allMatch)
        assertEquals(ListStatus.CONFIRMED, world.apply { connect() }.plan().listStatus)
    }

    @Test
    fun `AC-97 a lost copy whose photo is still on the phone is copied again without an alarm`() {
        disconnectAfterOne()
        loseRun("late.jpg")
        assertFalse("not before that", checked().allMatch)
        world.connect()
        val plan = world.plan()
        assertEquals(ListStatus.CONFIRMED, plan.listStatus)
        assertEquals(listOf("2023/11/late.jpg"), plan.copyAgain.map { it.path })
        assertTrue(world.copy(plan).isComplete)
        assertEquals(emptyList<String>(), noted())
        assertTrue(checked().allMatch)
        world.assertAllStoredOnce()
    }

    @Test
    fun `AC-97 the note stays if copying again fails`() {
        disconnectAfterOne()
        loseRun("late.jpg")
        world.connect()
        val plan = world.plan()
        world.phone.unreadable += "DCIM/late.jpg"
        val result = world.copy(plan)
        assertEquals(null to 1, result.stopped to result.copied)
        assertEquals(listOf("2023/11/late.jpg"), noted())
        assertFalse(checked().allMatch)
        // The scan cannot know either whether the photo that it cannot read is this one.
        assertEquals(ListStatus.INCOMPLETE, world.apply { connect() }.plan().listStatus)
    }

    @Test
    fun `AC-97 a copy that lost only its record is found, and still counts as copied by the app`() {
        disconnectAfterOne()
        loseRun()
        world.phone.remove("DCIM/late.jpg")
        world.connect()
        val result = world.backup()
        assertEquals(ListStatus.CONFIRMED, result.plan.listStatus)
        assertTrue(result.isComplete)
        assertFalse(world.index().files.getValue("2023/11/late.jpg").adopted)
        assertTrue(checked().allMatch)
        assertEquals(emptyList<String>(), noted())
    }

    /** The old record is not enough: its file was replaced on a computer, and that alone does not prevent a match. */
    @Test
    fun `AC-96 a lost copy is told although its content has an old record`() {
        world.disk.put(path("a.jpg"), "zz".toByteArray())
        world.phone.put("DCIM/z.jpg", "zz")
        world.phone.put("DCIM/later.jpg", "later")
        val plan = world.apply { connect() }.plan()
        assertEquals(listOf("DCIM/a.jpg", "DCIM/later.jpg"), plan.jobs.map { it.source.path })
        world.drive.fault = { if (it.name == "write" && it.path.endsWith("2.partial")) Fault.Disappear else null }
        assertEquals(1, world.copy(plan).copied)
        val copy = noted().single()
        loseRun(copy.substringAfterLast('/'))
        addRun("20270101-000000-0000000a.tsv", record("a.jpg", "zz", 2, adopted = true))
        world.phone.remove("DCIM/a.jpg")
        assertEquals(ListStatus.INCOMPLETE, checked().list)
        assertEquals(ListStatus.INCOMPLETE, world.apply { connect() }.plan().listStatus)
    }

    @Test
    fun `AC-98 a copy that cannot be noted is not reported, stops the run and is found by the next one`() {
        world.phone.put("DCIM/late.jpg", "late")
        world.phone.put("DCIM/later.jpg", "later")
        world.memory.refusesCopies = true
        val before = world.memory.lists.toMap()
        world.connect()
        val result = world.backup()
        assertEquals(StopReason.COPY_NOT_NOTED, result.stopped)
        assertEquals(listOf(Outcome.FAILED, Outcome.NOT_ATTEMPTED), result.items.map { it.outcome })
        assertEquals(0L, result.bytesCopied)
        assertEquals("a full phone must not cost the state", before, world.memory.lists)
        world.memory.refusesCopies = false
        world.connect()
        assertTrue(world.backup().isComplete)
        world.assertAllStoredOnce()
        assertTrue(checked().allMatch)
    }

    @Test
    fun `AC-98 a copy is noted before anyone can hear of it`() {
        world.phone.put("DCIM/late.jpg", "late")
        world.connect()
        val plan = world.plan()
        val copier = world.copier()
        world.memory.onStep = {
            if (it == "add" || it == "added") assertEquals(0 to 0L, copier.snapshot(plan, null).let { r -> r.copied to r.bytesCopied })
        }
        assertEquals(1, copier.run(plan, world.cancel, world.progress).copied)
    }

    /** Killed at every step on the phone. Then the drive loses all that this run wrote, and the photos leave the phone. */
    @Test
    fun `AC-99 whenever the app is killed, what it showed as copied is not forgotten`() {
        var step = 0
        var killed: Boolean
        do {
            step++
            killed = false
            val world = World().apply {
                phone.put("DCIM/a.jpg", "a")
                assertTrue(backup().isComplete)
                phone.put("DCIM/late.jpg", "late")
                phone.put("DCIM/later.jpg", "later")
                connect()
            }
            val old = world.runFiles().toSet()
            val plan = world.plan()
            val copier = world.copier()
            var number = 0
            world.memory.onStep = {
                if (++number == step) {
                    killed = true
                    throw ProcessStopped()
                }
            }
            try {
                copier.run(plan, world.cancel, world.progress).remember(world.memory)
            } catch (_: ProcessStopped) {
            }
            world.memory.onStep = {}
            val shown = copier.snapshot(plan, null).copied
            (world.runFiles() - old).forEach(world.disk::delete)
            world.stored().keys.filter { "late" in it }.forEach { world.disk.delete("${World.BACKUP}/$it") }
            listOf("late", "later").forEach { world.phone.remove("DCIM/$it.jpg") }
            val report = world.apply { connect() }.check()
            assertTrue("step $step, $shown shown", shown == 0 || !report.allMatch)
            val status = world.apply { connect() }.plan().listStatus
            assertTrue("step $step, $shown shown: $status", shown == 0 || status != ListStatus.CONFIRMED)
        } while (killed)
        assertTrue("$step steps", step >= 8)
    }

    @Test
    fun `AC-100 damaged notes are never taken for none`() {
        world.memory.damaged += world.key
        checked().let { assertTrue(it.list == ListStatus.UNKNOWN && !it.allMatch) }
        assertEquals(ListStatus.UNKNOWN, world.apply { connect() }.plan().listStatus)

        disconnectAfterOne()
        loseRun("late.jpg")
        world.phone.remove("DCIM/late.jpg")
        assertEquals("what can be read still counts", ListStatus.INCOMPLETE, checked().list)
        world.connect()
        assertEquals(ListStatus.INCOMPLETE, world.backup().plan.listStatus)
        assertTrue(checked().allMatch)
    }

    @Test
    fun `AC-96 a run that is stopped settles nothing`() {
        disconnectAfterOne()
        loseRun("late.jpg")
        world.phone.remove("DCIM/late.jpg")
        world.phone.put("DCIM/latest.jpg", "latest")
        val plan = world.apply { connect() }.plan()
        assertEquals(ListStatus.INCOMPLETE, plan.listStatus)
        world.phone.onRead = { if (it.endsWith("latest.jpg")) world.cancelled = true }
        val result = world.copy(plan)
        world.phone.onRead = {}
        world.cancelled = false
        assertEquals(StopReason.CANCELLED to true, result.stopped to (result.written != null))
        assertTrue("2023/11/late.jpg" in noted())
        assertEquals(ListStatus.INCOMPLETE, checked().list)
        assertEquals(ListStatus.INCOMPLETE, world.apply { connect() }.plan().listStatus)
    }

    @Test
    fun `AC-99 the notes stay if the list that covers them could not be saved`() {
        world.phone.put("DCIM/late.jpg", "late")
        world.memory.losesLists = true
        world.connect()
        assertTrue(world.backup().isComplete)
        assertEquals(listOf("2023/11/late.jpg"), noted())
        loseRun("late.jpg")
        world.phone.remove("DCIM/late.jpg")
        assertEquals("not only unknown", ListStatus.INCOMPLETE, checked().list)
    }

    @Test
    fun `AC-96 a drive that is just leaving is not said to have lost a copy`() {
        disconnectAfterOne()
        loseRun("late.jpg")
        world.phone.remove("DCIM/late.jpg")
        world.connect()
        world.drive.isLeaving = true
        val e = assertThrows(DriveException::class.java) { world.plan() }
        assertEquals(DriveError.GONE, e.error)
        assertEquals("only then", ListStatus.INCOMPLETE, world.apply { connect() }.plan().listStatus)
    }

    @Test
    fun `AC-96 a check tells the loss if nothing at all is left on the drive`() {
        val empty = World()
        empty.phone.put("DCIM/late.jpg", "late")
        empty.phone.put("DCIM/later.jpg", "later")
        val plan = empty.plan()
        empty.drive.fault = { if (it.name == "write" && it.path.endsWith("2.partial")) Fault.Disappear else null }
        assertEquals(1, empty.copy(plan).copied)
        empty.runFiles().forEach(empty.disk::delete)
        assertEquals(ListStatus.INCOMPLETE, empty.apply { connect() }.check().list)
    }

    @Test
    fun `AC-101 the place is the same for the backup folder and its parent, and another for a copy`() {
        val disk = FakeDisk()
        fun keyOf(drive: FakeDrive, name: String?): String {
            val located = BackupFolder.locateOrCreate(drive, name)
            return notesKey(located.backupId, DocId("${drive.disk.volumeId}:${located.root.value}"))
        }
        val key = keyOf(FakeDrive(disk), null)
        assertEquals(key, keyOf(FakeDrive(disk, World.BACKUP), World.BACKUP))
        assertEquals("names on the drive ignore case", notesKey("id", DocId("A-B:x/Y")), notesKey("id", DocId("a-b:X/y")))
        val copy = FakeDisk().also { copy -> disk.files().forEach(copy::put) }
        assertNotEquals(key, keyOf(FakeDrive(copy), null))
        disk.files().forEach { (path, bytes) -> disk.put("Copies/$path", bytes) }
        assertNotEquals(key, keyOf(FakeDrive(disk, "Copies"), "Copies"))
    }

    @Test
    fun `AC-101 a copied backup folder cannot match before a backup has ended there`() {
        val copy = FakeDisk().also { copy -> world.disk.files().forEach(copy::put) }
        world.drive = FakeDrive(copy, World.BACKUP)
        world.check().let { assertTrue(it.list == ListStatus.UNKNOWN && !it.allMatch) }
        world.drive = FakeDrive(copy, World.BACKUP)
        assertEquals(ListStatus.UNKNOWN, world.backup().plan.listStatus)
        world.drive = FakeDrive(copy, World.BACKUP)
        assertTrue(world.check().allMatch)
        assertTrue("and nothing changed for the first", checked().allMatch)
    }

    // Replaced or missing

    private fun record(name: String, content: String, at: Long, adopted: Boolean, source: DateSource? = null) =
        StoredFile("2023/11/$name", content.length.toLong(), sha256(content.toByteArray()), at, source, adopted)

    /** A run file as any version of the app could have written it. */
    private fun addRun(name: String, vararg files: StoredFile) {
        val drive = FakeDrive(world.disk, World.BACKUP)
        val file = drive.createFile(BackupFolder.layout(drive).runs, name)
        IndexWriter(drive.openWrite(file.id)) { 0 }.use { writer ->
            files.forEach(writer::add)
            writer.finish()
        }
    }

    @Test
    fun `AC-102 a path is only called replaced if the later file was found there`() {
        for (adopted in listOf(true, false)) for (source in listOf(null, DateSource.EXIF).filter { !adopted || it == null }) {
            val what = "$adopted $source"
            addRun("20270101-000000-0000000a.tsv", record("x.jpg", "old $what", 1, adopted = false, DateSource.EXIF))
            addRun("20270101-000001-0000000b.tsv", record("x.jpg", "new $what", 2, adopted, source))
            world.disk.put(path("x.jpg"), "new $what".toByteArray())
            val report = checked()
            val expected = listOf("2023/11/x.jpg")
            assertEquals(what, if (adopted) expected else emptyList<String>(), report.overwritten)
            assertEquals(what, if (adopted) emptyList<String>() else expected, report.missing)
            assertEquals(what, !adopted, report.hasProblems)
            world.runFiles().filter { "/20270101-" in it }.forEach(world.disk::delete)
        }
    }

    @Test
    fun `AC-102 the scan marks what it found, and other records look as before`() {
        world.disk.put(path("a.jpg"), "zz".toByteArray())
        world.phone.put("DCIM/z.jpg", "zz")
        world.connect()
        world.backup()
        assertTrue(world.index().files.getValue("2023/11/a.jpg").adopted)
        val line = StoredFile("a", 1, "b", 2, DateSource.EXIF).toLine()
        assertTrue(line, line.startsWith("F\ta\t1\tb\t2\tEXIF\t"))
        assertEquals(StoredFile("a", 1, "b", 2, null), StoredFile.parse(StoredFile("a", 1, "b", 2, null).toLine()))
    }

    @Test
    fun `AC-103 a check of nothing is no match`() {
        val empty = World()
        empty.phone.put("DCIM/x.jpg", "x")
        empty.phone.unreadable += "DCIM/x.jpg"
        assertFalse(empty.backup().isComplete)
        assertThrows(BackupException::class.java) { empty.apply { connect() }.check() }
    }
}
