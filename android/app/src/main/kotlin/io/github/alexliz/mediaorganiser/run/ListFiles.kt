package io.github.alexliz.mediaorganiser.run

import io.github.alexliz.mediaorganiser.core.CopyNotNoted
import io.github.alexliz.mediaorganiser.core.ListMemory
import io.github.alexliz.mediaorganiser.core.ListNotRemembered
import io.github.alexliz.mediaorganiser.core.NotedCopies
import io.github.alexliz.mediaorganiser.core.RunFile
import io.github.alexliz.mediaorganiser.core.StoredFile
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.Locale

/**
 * Two small files in [folder] for each backup. Whatever is not exactly as it was written counts as unknown.
 * - `backup-list`: the SHA-256 of what follows, then a line for each run file.
 * - `copies`: the number of lines that follow, then an `F` line for each copy, each with its own CRC. The number shows
 *   that lines are missing at the end.
 */
class ListFiles(private val folder: File) : ListMemory {

    @Synchronized
    override fun recall(key: String): List<RunFile>? =
        try {
            val text = file(key).readText()
            val body = text.substringAfter('\n', "")
            if (text.substringBefore('\n') != sha256(body)) null
            else body.split('\n').filter { it.isNotEmpty() }.map { line ->
                val (size, sha256, damagedLines, name) = line.split('\t', limit = 4)
                RunFile(name, size.toLong(), sha256, damagedLines.toInt())
            }
        } catch (_: IOException) {
            null
        } catch (_: RuntimeException) {
            null // too few fields, or not a number
        }

    /**
     * The old state is emptied and synced first. So nothing that happens later, not even a crash that undoes the
     * rename, can bring back a state that does not know the newest run file.
     */
    @Synchronized
    override fun remember(key: String, list: List<RunFile>) {
        val file = file(key)
        try {
            if (file.exists()) write(file, "")
        } catch (e: IOException) {
            if (!file.delete()) throw ListNotRemembered(e)
        }
        val body = list.joinToString("") { "${it.size}\t${it.sha256}\t${it.damagedLines}\t${it.name}\n" }
        val temporary = File(folder, "${file.name}.partial")
        try {
            write(temporary, "${sha256(body)}\n$body")
            if (!temporary.renameTo(file)) temporary.delete()
        } catch (_: IOException) {
            temporary.delete()
        }
    }

    @Synchronized
    override fun copies(key: String): NotedCopies {
        val file = copiesFile(key)
        return try {
            if (!file.exists()) return NotedCopies(emptyList(), allReadable = true)
            val text = file.readText()
            val lines = text.split('\n').drop(1).filter { it.isNotEmpty() }
            val copies = lines.mapNotNull(StoredFile::parse)
            val count = parseCount(text.take(COUNT_LENGTH))
            // One more line than counted: the app was killed before it could count, and told nobody of that copy.
            val whole = copies.size == lines.size && text.endsWith('\n') && (count == lines.size || count == lines.size - 1)
            NotedCopies(copies, whole)
        } catch (_: IOException) {
            NotedCopies(emptyList(), allReadable = false)
        }
    }

    @Synchronized
    override fun addCopy(key: String, copy: StoredFile) {
        val file = copiesFile(key)
        try {
            if (!file.exists()) replace(file, copiesText(emptyList()))
            RandomAccessFile(file, "rw").use {
                val end = it.length()
                try {
                    val header = ByteArray(COUNT_LENGTH).also { bytes -> it.read(bytes) }
                    // Never into the number: if that was cut short, it must stay damaged.
                    it.seek(maxOf(end, COUNT_LENGTH.toLong()))
                    // The line break in front keeps a line that was cut off from spoiling this one.
                    it.write("\n${copy.toLine()}\n".toByteArray())
                    parseCount(String(header))?.let { count ->
                        it.seek(0)
                        it.write(countLine(count + 1).toByteArray())
                    }
                    it.fd.sync()
                } catch (e: IOException) {
                    try {
                        it.setLength(end)
                    } catch (_: IOException) {
                        // Then the file counts as damaged.
                    }
                    throw e
                }
            }
        } catch (e: IOException) {
            throw CopyNotNoted(e)
        }
    }

    @Synchronized
    override fun keepCopies(key: String, copies: List<StoredFile>) {
        val file = copiesFile(key)
        if (copies.isEmpty() && !file.exists()) return
        try {
            replace(file, copiesText(copies))
        } catch (_: IOException) {
            // The old ones stay.
        }
    }

    private fun copiesText(copies: List<StoredFile>) = countLine(copies.size) + copies.joinToString("") { "${it.toLine()}\n" }
    private fun countLine(count: Int) = "%0${COUNT_LENGTH - 1}d\n".format(Locale.ROOT, count)
    private fun parseCount(line: String) = line.takeIf { it.endsWith('\n') }?.trimEnd()?.toIntOrNull()
    private fun copiesFile(key: String) = fileFor(folder, "copies", key, "tsv")
    private fun file(key: String) = fileFor(folder, "backup-list", key, "tsv")

    private fun write(file: File, text: String) = FileOutputStream(file).use {
        it.write(text.toByteArray())
        it.fd.sync()
    }

    private companion object {
        /** With the line break. Fixed, so that the number can be changed in its place. */
        const val COUNT_LENGTH = 11
    }
}

/** The old contents stay until the new ones are safely stored, because the phone's storage can be full. */
internal fun replace(file: File, text: String) {
    val temporary = File(file.path + ".partial")
    try {
        FileOutputStream(temporary).use {
            it.write(text.toByteArray())
            it.fd.sync()
        }
        if (!temporary.renameTo(file)) throw IOException("Could not replace ${file.name}.")
    } catch (e: IOException) {
        temporary.delete()
        throw e
    }
    // Otherwise a crash of the phone could undo the rename.
    FileChannel.open(file.absoluteFile.parentFile!!.toPath(), StandardOpenOption.READ).use { it.force(true) }
}

/** The phone's own file for one backup. The key comes from the drive, so it is not used as a file name. */
internal fun fileFor(folder: File, name: String, key: String, extension: String) =
    File(folder, "$name-${sha256(key).take(32)}.$extension")

private fun sha256(text: String) =
    MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
