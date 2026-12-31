package io.github.alexliz.mediaorganiser.run

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

class JournalTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `reads back what it wrote`() {
        val file = folder.root.resolve("last-run.txt")
        val journal = Journal(file)
        assertNull(journal.read())
        journal.start(1)
        assertEquals("START 1\n", file.readText())
        assertEquals(LastRun.Interrupted, journal.read())
        journal.end(2, complete = false, copied = 3, failed = 4)
        assertEquals("START 1\nEND 2 incomplete 3 4\n", file.readText())
        assertEquals(LastRun.Ended(2, false, 3, 4), journal.read())
        journal.start(5)
        assertEquals(LastRun.Interrupted, journal.read())
        journal.end(6, complete = true, copied = 7, failed = 0)
        assertEquals(LastRun.Ended(6, true, 7, 0), journal.read())
    }

    @Test
    fun `problems are noted once, after a run that ended, until the next one starts`() {
        val file = folder.root.resolve("last-run.txt")
        val journal = Journal(file)
        journal.problems()
        assertNull("no run yet", journal.read())
        journal.start(1)
        journal.problems()
        assertEquals(LastRun.Interrupted, journal.read())
        assertEquals("START 1\n", file.readText())
        journal.end(2, complete = true, copied = 3, failed = 0)
        repeat(2) { journal.problems() }
        assertEquals("START 1\nEND 2 complete 3 0\nPROBLEMS\n", file.readText())
        assertEquals(LastRun.Ended(2, true, 3, 0, problemsSince = true), journal.read())
        journal.start(4)
        journal.end(5, complete = true, copied = 0, failed = 0)
        assertEquals(LastRun.Ended(5, true, 0, 0, problemsSince = false), journal.read())
    }

    @Test
    fun `anything unreadable counts as interrupted`() {
        val file = folder.root.resolve("last-run.txt")
        listOf("", "START 1\nEND", "START 1\nEND 2 complete", "\u0000").forEach {
            file.writeText(it)
            assertEquals(it, LastRun.Interrupted, Journal(file).read())
        }
    }

    @Test
    fun `AC-89 a lost list is noted at the start and until the next complete run`() {
        val file = folder.root.resolve("last-run.txt")
        val journal = Journal(file)
        assertNull(journal.listLostSince())
        journal.start(1, listLost = true)
        assertEquals("also if the app is killed now", 1L, Journal(file).listLostSince())
        assertEquals(LastRun.Interrupted, journal.read())
        journal.end(2, complete = true, copied = 0, failed = 0)
        assertEquals(LastRun.Ended(2, true, 0, 0), journal.read())
        assertEquals("found by this run, so its own end does not settle it", 1L, journal.listLostSince())
        repeat(2) {
            journal.start(3)
            assertEquals(1L, journal.listLostSince())
            journal.end(4, complete = false, copied = 0, failed = 1)
            assertEquals(1L, journal.listLostSince())
        }
        journal.start(5)
        journal.end(6, complete = true, copied = 0, failed = 0)
        assertNull(journal.listLostSince())
        journal.start(7)
        assertNull(journal.listLostSince())
    }

    /** A directory in the place of the temporary file fails like a full storage: nothing new can be written. */
    @Test
    fun `AC-95 a start that is refused leaves every earlier note as it was`() {
        val file = folder.root.resolve("last-run.txt")
        val journal = Journal(file)
        journal.start(1, listLost = true)
        journal.end(2, complete = true, copied = 3, failed = 0)
        journal.problems()
        val before = file.readText()
        val blocker = folder.root.resolve("last-run.txt.partial/x").apply { mkdirs() }
        for (lost in listOf(true, false)) {
            assertThrows(IOException::class.java) { journal.start(4, lost) }
            assertEquals(before, file.readText())
        }
        assertEquals(LastRun.Ended(2, true, 3, 0, problemsSince = true), journal.read())
        assertEquals(1L, journal.listLostSince())
        blocker.parentFile!!.deleteRecursively()
        journal.start(5)
        assertEquals("START 5 LIST_LOST_EARLIER 1\n", file.readText())
        assertEquals("no temporary file stays", listOf(file), folder.root.listFiles()!!.toList())
    }

    @Test
    fun `AC-95 notes that cannot be read are not replaced`() {
        val file = folder.root.resolve("last-run.txt")
        Journal(file).start(1, listLost = true)
        try {
            assertTrue(file.setReadable(false))
            assertThrows(IOException::class.java) { Journal(file).start(2) }
        } finally {
            file.setReadable(true)
        }
        assertEquals(1L, Journal(file).listLostSince())
    }

    @Test
    fun `AC-94 each backup has its own journal, whatever its ID looks like`() {
        val journals = Journals(folder.root)
        journals.of("a").start(1, listLost = true)
        assertEquals(BackupNotes("a", LastRun.Interrupted, 1), journals.notes("a"))
        assertEquals(BackupNotes("../b/", null, null), journals.notes("../b/"))
        journals.of("../b/").start(2)
        journals.of("../b/").end(3, complete = true, copied = 4, failed = 0)
        journals.of("../b/").problems()
        assertEquals(BackupNotes("a", LastRun.Interrupted, 1), Journals(folder.root).notes("a"))
        assertEquals(BackupNotes("../b/", LastRun.Ended(3, true, 4, 0, problemsSince = true), null), Journals(folder.root).notes("../b/"))
        assertEquals("nothing outside the folder", 2, folder.root.listFiles()!!.size)
    }
}
