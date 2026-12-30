package io.github.alexliz.mediaorganiser.run

import io.github.alexliz.mediaorganiser.core.BackupException
import io.github.alexliz.mediaorganiser.core.Finding
import io.github.alexliz.mediaorganiser.core.FindingNotSaved
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FindingFileTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val file by lazy { folder.root.resolve("findings.tsv") }
    private val a = Finding("2024/03/a\tb.jpg", "sha-a", 1)
    private val b = Finding("2024/03/b.jpg", "sha-b", 2)
    private var added = 0
    private fun open() = FindingFile(file) { added++ }

    @Test
    fun `keeps findings for the next start of the app, each once`() {
        assertEquals(emptyList<Finding>(), open().all())
        open().apply { add(a); add(b); add(a) }
        open().add(b)
        assertEquals(listOf(a, b), open().all())
        assertEquals(2, added)
        assertEquals("\n${a.toLine()}\n\n${b.toLine()}\n", file.readText())
    }

    @Test
    fun `a line that was cut off costs only itself`() {
        open().add(a)
        for (cut in 0..file.length().toInt()) {
            val whole = "\n${a.toLine()}\n"
            file.writeText(whole + "\n${b.toLine()}\n".take(cut))
            open().add(b)
            assertEquals("cut at $cut", listOf(a, b), open().all())
        }
    }

    @Test
    fun `what cannot be written is remembered, reported and written later`() {
        file.writeText("")
        assertTrue(file.setReadOnly())
        val log = open()
        assertThrows(FindingNotSaved::class.java) { log.add(a) }
        assertEquals(listOf(a), log.all())
        assertThrows(FindingNotSaved::class.java) { log.add(b) }
        assertEquals("another process does not know them", emptyList<Finding>(), open().all())
        assertEquals(0, added)
        file.setWritable(true)
        log.add(b)
        assertEquals(listOf(a, b), open().all())
        assertEquals(2, added)
    }

    @Test
    fun `a list that cannot be read is not an empty list`() {
        assertTrue(file.mkdir())
        val log = open()
        assertThrows(BackupException::class.java) { log.all() }
        assertThrows(FindingNotSaved::class.java) { log.add(a) }
        file.delete()
        assertEquals("not forgotten", listOf(a), log.all())
    }
}
