package io.github.alexliz.mediaorganiser.core

import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream

@JvmInline
value class DocId(val value: String)

data class DriveEntry(val id: DocId, val name: String, val isFolder: Boolean, val size: Long)

enum class DriveError { GONE, FULL, FILE_TOO_LARGE, NAME_TAKEN, READ_ONLY, IO }

class DriveException(val error: DriveError, message: String, cause: Throwable? = null) : Exception(message, cause)

data class Space(val freeBytes: Long, val blockBytes: Long)

interface DriveOutput : Closeable {
    val stream: OutputStream

    /** Must throw if the data could not be written to the drive. */
    fun sync()
}

/**
 * The backup folder on the drive. All calls block and throw [DriveException] on failure.
 *
 * One instance belongs to one connection of the drive: once the connection is known to be lost,
 * every later call reports [DriveError.GONE], even if the drive has come back.
 */
interface Drive {
    /** The backup folder. */
    val root: DocId

    /** Where the backup folder is, among all drives and folders. See [notesKey]. */
    val place: DocId get() = root

    /** True only if this is still the same connection to the same backup. */
    fun isPresent(): Boolean

    /**
     * As [isPresent], but takes a moment to be sure. A drive that was just pulled out can seem to be there for a second
     * longer. Ask this before a file is held to be damaged, because that is remembered for ever.
     */
    fun isStillPresent(): Boolean = isPresent()
    fun list(folder: DocId): List<DriveEntry>

    /** Direct lookup, ignoring case. */
    fun find(folder: DocId, name: String): DriveEntry?
    fun createFolder(parent: DocId, name: String): DriveEntry

    /** Throws NAME_TAKEN if the name was altered. */
    fun createFile(parent: DocId, name: String): DriveEntry
    fun openRead(id: DocId): InputStream
    fun openWrite(id: DocId): DriveOutput

    /** Throws NAME_TAKEN if the name was altered. */
    fun rename(id: DocId, newName: String): DriveEntry

    /** Throws NAME_TAKEN if the target exists. */
    fun move(id: DocId, from: DocId, to: DocId): DriveEntry

    /** Must refuse folders. */
    fun deleteFile(id: DocId)
    fun space(fileOnDrive: DocId): Space

    /** True only when proven. */
    fun refusesLargeFiles(probe: DocId): Boolean
}
