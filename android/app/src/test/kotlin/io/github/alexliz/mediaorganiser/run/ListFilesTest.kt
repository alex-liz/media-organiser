package io.github.alexliz.mediaorganiser.run

import io.github.alexliz.mediaorganiser.core.CopyNotNoted
import io.github.alexliz.mediaorganiser.core.DateSource
import io.github.alexliz.mediaorganiser.core.ListNotRemembered
import io.github.alexliz.mediaorganiser.core.NotedCopies
import io.github.alexliz.mediaorganiser.core.RunFile
import io.github.alexliz.mediaorganiser.core.StoredFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ListFilesTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val files get() = ListFiles(folder.root)
    private val old = listOf(RunFile("20261228-143022-1a2b3c4d.tsv", 123, "sha-1", 0))
    private val new = old + RunFile("20261229-080000-ä b.tsv", 0, "sha-2", 7)
    private fun stateFile() = folder.root.listFiles()!!.single()

    @Test
    fun `AC-80 keeps the state of each backup for the next start of the app`() {
        assertNull(files.recall("a"))
        files.remember("a", old)
        files.remember("a", new)
        files.remember("../b/", emptyList())
        assertEquals(new, files.recall("a"))
        assertEquals("known to be empty", emptyList<RunFile>(), files.recall("../b/"))
        assertNull(files.recall("c"))
        assertEquals("no temporary files, and nothing outside", 2, folder.root.listFiles()!!.size)
    }

    @Test
    fun `AC-80 a state that was cut short or changed anywhere is unknown`() {
        files.remember("a", new)
        val whole = stateFile().readBytes()
        for (i in whole.indices) {
            stateFile().writeBytes(whole.copyOf(i))
            assertNull("cut at $i", files.recall("a"))
            stateFile().writeBytes(whole.copyOf().also { it[i] = (it[i] + 1).toByte() })
            assertNull("changed at $i", files.recall("a"))
        }
        stateFile().writeBytes(whole + '\n'.code.toByte())
        assertNull(files.recall("a"))
        stateFile().writeBytes(whole)
        assertEquals(new, files.recall("a"))
    }

    @Test
    fun `AC-83 a state that cannot be saved leaves nothing known`() {
        files.remember("a", old)
        assertTrue(folder.root.resolve("${stateFile().name}.partial").mkdir()) // so the new state cannot be written
        files.remember("a", new)
        assertNull(files.recall("a"))
    }

    @Test
    fun `AC-83 an old state that cannot be replaced, emptied or removed is reported`() {
        files.remember("a", old)
        val file = stateFile()
        try {
            assertTrue(file.setReadOnly())
            assertTrue(folder.root.setWritable(false))
            assertThrows(ListNotRemembered::class.java) { files.remember("a", new) }
            assertEquals(old, files.recall("a"))
        } finally {
            folder.root.setWritable(true)
        }
        files.remember("a", new)
        assertEquals("removed instead of emptied", new, files.recall("a"))
    }

    private fun copy(name: String) = StoredFile("2024/03/$name", 5, "sha-$name", 7, DateSource.EXIF)
    private val a = copy("a.jpg")
    private val b = copy("b \t\n\u00e4.jpg")
    private val c = copy("c.jpg")
    private fun noted(vararg copies: StoredFile) = NotedCopies(copies.toList(), allReadable = true)

    @Test
    fun `AC-96 keeps the copies of each backup for the next start of the app`() {
        assertEquals(noted(), files.copies("x"))
        files.keepCopies("x", emptyList())
        assertEquals("nothing to do", 0, folder.root.listFiles()!!.size)
        files.addCopy("x", a)
        files.addCopy("x", b)
        files.addCopy("../y", c)
        assertEquals(noted(a, b), files.copies("x"))
        assertEquals(noted(c), files.copies("../y"))
        files.keepCopies("x", listOf(b))
        files.addCopy("x", c)
        assertEquals(noted(b, c), files.copies("x"))
        files.keepCopies("x", emptyList())
        assertEquals(noted(), files.copies("x"))
        assertEquals("no temporary files", 2, folder.root.listFiles()!!.size)
    }

    @Test
    fun `AC-100 copies that were cut short or changed anywhere are never taken for fewer`() {
        listOf(a, b, c).forEach { files.addCopy("x", it) }
        val whole = stateFile().readBytes()
        val all = noted(a, b, c)
        for (i in whole.indices) {
            stateFile().writeBytes(whole.copyOf(i))
            assertFalse("cut at $i", files.copies("x").allReadable)
            for (change in listOf(1, 255)) {
                stateFile().writeBytes(whole.copyOf().also { it[i] = (it[i] + change).toByte() })
                files.copies("x").let { assertTrue("changed at $i: $it", it == all || !it.allReadable) }
            }
        }
        stateFile().writeBytes(whole)
        assertEquals(all, files.copies("x"))
    }

    @Test
    fun `AC-100 what is added to damaged copies can be read, and they stay damaged until they are replaced`() {
        files.addCopy("x", a)
        val whole = stateFile().readBytes()
        for (i in whole.indices) {
            stateFile().writeBytes(whole.copyOf(i))
            files.addCopy("x", b)
            val now = files.copies("x")
            assertTrue("cut at $i: $now", b in now.files && (!now.allReadable || a in now.files))
        }
        files.keepCopies("x", listOf(c))
        assertEquals(noted(c), files.copies("x"))
    }

    /** The steps of adding a copy: the line, then the number. */
    @Test
    fun `AC-99 killed while a copy is added, nothing noted before is lost`() {
        files.addCopy("x", a)
        val before = stateFile().readBytes()
        files.addCopy("x", b)
        val after = stateFile().readBytes()
        for (length in before.size..after.size) {
            stateFile().writeBytes(before + after.copyOfRange(before.size, length))
            val now = files.copies("x")
            assertTrue("$length", a in now.files)
            assertTrue("$length", now.allReadable == (length == before.size || length == after.size) || now.files == listOf(a))
        }
        assertEquals("the line without the number", noted(a, b), files.copies("x"))
    }

    @Test
    fun `AC-99 copies that cannot be replaced or added stay as they were`() {
        files.addCopy("x", a)
        val file = stateFile()
        val blocker = folder.root.resolve("${file.name}.partial/x").apply { mkdirs() }
        files.keepCopies("x", emptyList())
        assertEquals(noted(a), files.copies("x"))
        blocker.parentFile!!.deleteRecursively()
        assertTrue(file.setReadOnly())
        assertThrows(CopyNotNoted::class.java) { files.addCopy("x", b) }
        assertEquals(noted(a), files.copies("x"))
        assertTrue(file.setWritable(true))
        assertTrue(folder.root.setWritable(false))
        try {
            assertThrows("the first copy of another backup", CopyNotNoted::class.java) { files.addCopy("y", b) }
        } finally {
            folder.root.setWritable(true)
        }
        assertEquals(noted(), files.copies("y"))
        assertTrue(file.delete() && file.mkdir())
        assertFalse("cannot be read", files.copies("x").allReadable)
    }
}
