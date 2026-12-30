package io.github.alexliz.mediaorganiser.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.OutputStream

class BackupIndexTest {
    private class MemoryOutput : DriveOutput {
        val bytes = ByteArrayOutputStream()
        var syncs = 0
        var failWrites = false
        override val stream = object : OutputStream() {
            override fun write(b: Int) = bytes.write(b)
            override fun write(b: ByteArray) {
                if (failWrites) throw DriveException(DriveError.IO, "failed")
                bytes.write(b)
            }
        }

        override fun sync() { syncs++ }
        override fun close() = Unit
        fun lines() = bytes.toString("UTF-8").split('\n').dropLast(1)
    }

    private fun file(path: String, at: Long = 0) = StoredFile(path, 5, "sha-$path", at, DateSource.EXIF)

    private fun run(vararg files: StoredFile, closed: Boolean = true): List<String> = MemoryOutput().let { out ->
        IndexWriter(out).apply { files.forEach(::add); if (closed) finish() }
        out.lines()
    }

    @Test
    fun `round trip with awkward names`() {
        val name = "a\tb\nc\rd\\n\\é😀.jpg"
        val stored = StoredFile("2024/03/x.jpg", 12, "ab", 34, null)
        val source = SourceRecord("ab", "dev", "SM-S916B", item("DCIM/$name", 12, modifiedSeconds = null, takenMillis = -5))
        val out = MemoryOutput()
        IndexWriter(out).apply { add(stored); add(source); finish() }
        assertEquals(3, out.lines().size)
        val index = BackupIndex.parse(listOf(out.lines()))
        assertEquals(mapOf(stored.path to stored), index.files)
        assertEquals(listOf(source.copy(item = source.item.copy(uri = ""))), index.sources.toList())
        assertEquals(0, index.damagedLines)
        assertEquals(emptySet<String>(), index.suspect)
    }

    @Test
    fun `damaged lines are ignored and counted`() {
        val lines = run(file("a"), file("b"), file("c"))
        val damaged = listOf(lines[0], lines[1].replace("sha-b", "sha-x"), lines[2].dropLast(3), "\u0000\uFFFD", "", lines[3])
        val index = BackupIndex.parse(listOf(damaged))
        assertEquals(setOf("a"), index.files.keys)
        assertEquals(4, index.damagedLines)
    }

    @Test
    fun `later records win, ignoring case`() {
        val index = BackupIndex.parse(listOf(run(file("A.jpg", 1), file("b")), run(file("a.jpg", 2))))
        assertEquals(setOf("a.jpg", "b"), index.files.keys)
        assertEquals(2, index.files.getValue("a.jpg").copiedAtMillis)
    }

    @Test
    fun `AC-65 the last 8 GiB of an unclosed run are suspect, whatever the clock said`() {
        val files = arrayOf(file("old", 0), file("edge", 40_000), file("mid", 99_000), file("last", 100_000))
        assertEquals(setOf("old", "edge", "mid", "last"), BackupIndex.parse(listOf(run(*files, closed = false))).suspect)
        assertEquals(emptySet<String>(), BackupIndex.parse(listOf(run(*files))).suspect)
        // A later record for the same path settles it.
        val later = run(file("MID", 200_000))
        assertEquals(setOf("old", "edge", "last"), BackupIndex.parse(listOf(run(*files, closed = false), later)).suspect)

        val gib = 1L shl 30
        fun sized(path: String, size: Long, at: Long) = StoredFile(path, size, "sha-$path", at, null)
        listOf(listOf(1L, 2, 3, 4), listOf(9_000_000L, 2, 3, 4), listOf(1L, 2, 9_000_000, 4)).forEach { times ->
            fun suspects(vararg sizes: Long) =
                BackupIndex.parse(listOf(run(*Array(4) { sized("$it", sizes[it], times[it]) }, closed = false))).suspect
            assertEquals("exactly 8 GiB is not more than 8 GiB", setOf("1", "2", "3"), suspects(1, 1, 3 * gib, 5 * gib))
            assertEquals("the file that passes the limit counts", setOf("2", "3"), suspects(1, 1, 4 * gib, 5 * gib))
            assertEquals(setOf("3"), suspects(1, 1, 1, 9 * gib))
        }
    }

    @Test
    fun `AC-65 a closed run with a damaged line counts as unclosed`() {
        val lines = run(file("a"), file("b"))
        listOf(listOf(lines[0], "garbage") + lines.drop(1), listOf(lines[0].dropLast(1)) + lines.drop(1)).forEach {
            assertTrue("b" in BackupIndex.parse(listOf(it)).suspect)
        }
    }

    @Test
    fun `a finding applies to exactly its record, wherever it stands`() {
        val finding = Finding("A.jpg", "sha-a.jpg", 7)
        assertEquals(finding, Finding.parse(finding.toLine()))
        assertEquals(null, Finding.parse(finding.toLine().dropLast(1)))
        assertEquals(null, Finding.parse(run(file("a.jpg", 7))[0]))
        val record = run(file("a.jpg", 7), file("b", 7))
        val bad = listOf(finding.toLine(), run()[0])
        listOf(listOf(record, bad), listOf(bad, record)).forEach {
            val index = BackupIndex.parse(it)
            assertEquals(setOf("a.jpg"), index.damaged)
            assertEquals(setOf(finding), index.findings)
        }
        BackupIndex.parse(listOf(record), logged = listOf(finding)).let {
            assertEquals(setOf("a.jpg"), it.damaged)
            assertEquals("not on the drive", emptySet<Finding>(), it.findings)
        }
        // Another copy at the same path, at another time or with other content, is not affected.
        listOf(file("a.jpg", 8), file("a.jpg", 7).copy(sha256 = "other")).forEach {
            assertEquals(emptySet<String>(), BackupIndex.parse(listOf(record, bad, run(it))).damaged)
        }
    }

    @Test
    fun `a damaged path is not suspect as well`() {
        val index = BackupIndex.parse(listOf(run(file("a", 7), closed = false)), listOf(Finding("a", "sha-a", 7)))
        assertEquals(emptySet<String>(), index.suspect)
        assertEquals(setOf("a"), index.damaged)
    }

    @Test
    fun `AC-56 an index file written by the first version is read as before`() {
        val f = "F\t2024/03/x.jpg\t12\tab\t34\tEXIF"
        val s = "S\tab\t12\tdev\tSM\texternal_primary\tDCIM/x.jpg\t1700000000\t\tv1\t5"
        fun line(body: String) =
            "$body\t" + java.util.zip.CRC32().apply { update(body.toByteArray()) }.value.toString(16).padStart(8, '0')
        val index = BackupIndex.parse(listOf(listOf(line(f), line(s), line("E"))))
        assertEquals(setOf("2024/03/x.jpg"), index.files.keys)
        assertEquals(1, index.sources.size)
        assertEquals(0, index.damagedLines + index.suspect.size + index.damaged.size + index.findings.size)
    }

    @Test
    fun `the end record must be the last line`() {
        val lines = run(file("a"))
        assertEquals(setOf("a"), BackupIndex.parse(listOf(lines + "garbage")).suspect)
    }

    @Test
    fun `syncs every 20 records or 5 seconds`() {
        var time = 0L
        val out = MemoryOutput()
        val writer = IndexWriter(out) { time }
        repeat(19) { writer.add(file("$it")) }
        assertEquals(0, out.syncs)
        writer.add(file("20"))
        assertEquals(1, out.syncs)
        time = 5_000
        writer.add(file("21"))
        assertEquals(2, out.syncs)
    }

    @Test
    fun `a failed write cannot be followed by an end record`() {
        val out = MemoryOutput()
        val writer = IndexWriter(out)
        writer.add(file("a"))
        out.failWrites = true
        assertThrows(DriveException::class.java) { writer.add(file("b")) }
        out.failWrites = false
        assertThrows(DriveException::class.java) { writer.finish() }
        assertFalse(out.lines().any { it.startsWith("E") })
    }
}
