package io.github.alexliz.mediaorganiser.run

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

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
}
