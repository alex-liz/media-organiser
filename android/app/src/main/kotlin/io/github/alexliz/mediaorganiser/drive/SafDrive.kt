package io.github.alexliz.mediaorganiser.drive

import android.content.ContentResolver
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import io.github.alexliz.mediaorganiser.core.BackupFolder
import io.github.alexliz.mediaorganiser.core.DocId
import io.github.alexliz.mediaorganiser.core.Drive
import io.github.alexliz.mediaorganiser.core.DriveEntry
import io.github.alexliz.mediaorganiser.core.DriveError
import io.github.alexliz.mediaorganiser.core.DriveException
import io.github.alexliz.mediaorganiser.core.DriveOutput
import io.github.alexliz.mediaorganiser.core.Space
import io.github.alexliz.mediaorganiser.run.ConnectedDrive
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * A folder on the drive, reached through Android's folder picker grant.
 *
 * One instance belongs to one connection. Once the drive is found to be gone, or to have been away, every later call
 * throws GONE. With [backupId], the drive only counts as present while it holds that backup.
 */
class SafDrive(
    private val resolver: ContentResolver,
    private val tree: Uri,
    override val root: DocId,
    private val backupId: String?,
) : ConnectedDrive {
    @Volatile
    private var lost = false
    private var anchor: Anchor? = null

    /** A file kept open to recognise the connection: while it is open, the same file has the same device and inode. */
    private class Anchor(val file: ParcelFileDescriptor, val id: DocId, val identity: Pair<Long, Long>) {
        var checkedAt = System.nanoTime()
    }

    /**
     * From now on, notice if the drive drops out and comes back between two calls. Costs one open file until [close].
     * Does nothing if it is already watching.
     */
    override fun watchConnection() = access {
        if (anchor != null) return@access
        val id = BackupFolder.idFile(this)?.id ?: throw DriveException(DriveError.GONE, "The backup's ID file is missing.")
        val file = openDescriptor(id, "r")
        try {
            val identity = identity(file)
            // Without stable inodes the comparison would be meaningless, so leave it out.
            if (openDescriptor(id, "r").use(::identity) == identity) anchor = Anchor(file, id, identity)
        } finally {
            if (anchor == null) file.closeQuietly()
        }
    }

    override fun close() {
        anchor?.file?.closeQuietly()
        anchor = null
    }

    override fun isPresent(): Boolean {
        if (lost) return false
        val present = try {
            isReachable() && (backupId == null || BackupFolder.readId(QuietReader()) == backupId) && isSameConnection()
        } catch (_: Exception) {
            false
        }
        if (!present) lost = true
        return present
    }

    /** Until Android has unmounted a drive that was pulled out, it answers from memory as if the drive were there. */
    override fun isStillPresent(): Boolean {
        val until = System.nanoTime() + SETTLE_NANOS
        while (isPresent()) {
            if (System.nanoTime() > until) return true
            Thread.sleep(SETTLE_STEP_MILLIS)
        }
        return false
    }

    /** Only asks Android whether the folder can be reached: cheap, and opens no file. */
    fun isReachable(): Boolean =
        try {
            queryDocument(root) != null
        } catch (_: Exception) {
            false
        }

    private fun isSameConnection(): Boolean {
        val anchor = anchor ?: return true
        val same = openDescriptor(anchor.id, "r").use(::identity) == anchor.identity
        if (same) anchor.checkedAt = System.nanoTime()
        return same
    }

    /** Before each change on the drive. A drive cannot drop out, be checked and mounted again within the interval. */
    private fun requireSameConnection() {
        val anchor = anchor ?: return
        if (System.nanoTime() - anchor.checkedAt > CONNECTION_CHECK_NANOS && !isPresent()) throw gone()
    }

    private fun identity(file: ParcelFileDescriptor): Pair<Long, Long> =
        Os.fstat(file.fileDescriptor).let { it.st_dev to it.st_ino }

    override fun list(folder: DocId): List<DriveEntry> = access {
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, folder.value)
        val cursor = resolver.query(uri, COLUMNS, null, null, null) ?: throw ioError("The folder could not be listed.")
        cursor.use {
            val extras = it.extras
            if (extras?.getString(DocumentsContract.EXTRA_ERROR) != null || extras?.getBoolean(DocumentsContract.EXTRA_LOADING) == true) {
                throw ioError("The folder could not be listed completely.")
            }
            buildList { while (it.moveToNext()) add(entry(it)) }
        }
    }

    override fun find(folder: DocId, name: String): DriveEntry? = access {
        try {
            queryDocument(childId(folder, name))
        } catch (_: Exception) {
            // The provider reports a missing file in several ways: no answer, or one of several exceptions.
            // Make sure that it is only the file.
            if (!isReachable()) throw gone()
            null
        }
    }

    override fun createFolder(parent: DocId, name: String): DriveEntry = create(parent, name, Document.MIME_TYPE_DIR)

    override fun createFile(parent: DocId, name: String): DriveEntry = create(parent, name, FILE_TYPE)

    private fun create(parent: DocId, name: String, type: String): DriveEntry = access {
        requireSameConnection()
        if (find(parent, name) != null) throw nameTaken(name)
        val uri = DocumentsContract.createDocument(resolver, documentUri(parent), type, name)
            ?: throw ioError("\"$name\" could not be created.")
        entryNamed(name, uri, isFolder = type == Document.MIME_TYPE_DIR)
    }

    override fun rename(id: DocId, newName: String): DriveEntry = access {
        requireSameConnection()
        requireIncoming(id)
        if (find(parentOf(id), newName) != null) throw nameTaken(newName)
        val uri = DocumentsContract.renameDocument(resolver, documentUri(id), newName)
            ?: throw ioError("The file could not be renamed.")
        entryNamed(newName, uri, isFolder = false)
    }

    override fun move(id: DocId, from: DocId, to: DocId): DriveEntry = access {
        requireSameConnection()
        requireIncoming(id)
        val name = nameOf(id)
        if (find(to, name) != null) throw nameTaken(name)
        val uri = DocumentsContract.moveDocument(resolver, documentUri(id), documentUri(from), documentUri(to))
            ?: throw ioError("The file could not be moved.")
        entryNamed(name, uri, isFolder = false)
    }

    override fun deleteFile(id: DocId) = access {
        requireSameConnection()
        requireIncoming(id)
        val entry = queryDocument(id) ?: throw ioError("The file to delete was not found.")
        check(!entry.isFolder) { "Folders must never be deleted" }
        if (!DocumentsContract.deleteDocument(resolver, documentUri(id))) throw ioError("The file could not be deleted.")
    }

    override fun openRead(id: DocId): InputStream = access {
        val file = openDescriptor(id, "r")
        val input = FileInputStream(file.fileDescriptor)
        object : InputStream() {
            override fun read(): Int = access { input.read() }
            override fun read(b: ByteArray, off: Int, len: Int): Int = access { input.read(b, off, len) }
            override fun close() = file.close()
        }
    }

    override fun openWrite(id: DocId): DriveOutput = access {
        requireSameConnection()
        requireOwnFile(id)
        val file = openDescriptor(id, "w")
        val output = FileOutputStream(file.fileDescriptor)
        object : DriveOutput {
            override val stream = object : OutputStream() {
                override fun write(b: Int) = write(byteArrayOf(b.toByte()))
                override fun write(b: ByteArray, off: Int, len: Int) = access { output.write(b, off, len) }
            }

            override fun sync() = access { Os.fsync(file.fileDescriptor) }

            /** Always closes, also when the drive is gone: an open file gets the app killed. */
            override fun close() =
                try {
                    file.close()
                } catch (e: IOException) {
                    throw DriveException(errorOf(e), e.message ?: "The file could not be closed.", e)
                }
        }
    }

    override fun space(fileOnDrive: DocId): Space = access {
        openDescriptor(fileOnDrive, "r").use {
            val stat = Os.fstatvfs(it.fileDescriptor)
            Space(freeBytes = stat.f_bavail * stat.f_frsize, blockBytes = stat.f_frsize)
        }
    }

    override fun refusesLargeFiles(probe: DocId): Boolean = access {
        openDescriptor(probe, "w").use {
            try {
                Os.lseek(it.fileDescriptor, LARGE_BYTES, OsConstants.SEEK_SET)
                false // proves nothing
            } catch (e: ErrnoException) {
                if (e.errno != OsConstants.EINVAL) throw e
                true
            }
        }
    }

    /** Runs a call and gives any failure its [DriveError]. */
    private inline fun <T> access(action: () -> T): T {
        if (lost) throw gone()
        try {
            return action()
        } catch (e: DriveException) {
            if (e.error == DriveError.GONE) lost = true
            // The caller asked for a free name or a listing; that alone does not say whether the drive is still there.
            if (e.error == DriveError.IO && !isPresent()) throw gone(e)
            throw e
        } catch (e: Exception) {
            if (!isPresent()) throw gone(e)
            throw DriveException(errorOf(e), e.message ?: e.javaClass.simpleName, e)
        }
    }

    private fun openDescriptor(id: DocId, mode: String): ParcelFileDescriptor =
        resolver.openFileDescriptor(documentUri(id), mode) ?: throw ioError("The file could not be opened.")

    private fun queryDocument(id: DocId): DriveEntry? =
        (resolver.query(documentUri(id), COLUMNS, null, null, null) ?: throw ioError("No answer from the drive."))
            .use { if (it.moveToFirst()) entry(it) else null }

    private fun entry(cursor: Cursor) = DriveEntry(
        id = DocId(cursor.getString(0)),
        name = cursor.getString(1),
        isFolder = cursor.getString(2) == Document.MIME_TYPE_DIR,
        size = cursor.getLong(3),
    )

    /** The provider silently changes names that are taken or not allowed. */
    private fun entryNamed(expected: String, uri: Uri, isFolder: Boolean): DriveEntry {
        val id = DocId(DocumentsContract.getDocumentId(uri))
        if (nameOf(id) != expected) throw nameTaken(expected)
        return DriveEntry(id, expected, isFolder, size = 0)
    }

    private fun documentUri(id: DocId): Uri = DocumentsContract.buildDocumentUriUsingTree(tree, id.value)

    private fun requireIncoming(id: DocId) = check("/${BackupFolder.META}/${BackupFolder.INCOMING}/" in "/${pathOf(id)}") {
        "Only files in ${BackupFolder.INCOMING} may be renamed, moved or deleted"
    }

    private fun requireOwnFile(id: DocId) = check("/${BackupFolder.META}/" in "/${pathOf(id)}") {
        "Only the app's own files may be written"
    }

    private fun gone(cause: Throwable? = null) =
        DriveException(DriveError.GONE, "The drive disconnected.", cause).also { lost = true }

    private fun nameTaken(name: String) = DriveException(DriveError.NAME_TAKEN, "The name \"$name\" is taken or not allowed.")
    private fun ioError(message: String) = DriveException(DriveError.IO, message)

    /** For [isPresent]: reads the backup ID without the failure handling that calls [isPresent]. */
    private inner class QuietReader : Drive by this@SafDrive {
        override val root get() = this@SafDrive.root
        override fun find(folder: DocId, name: String) = queryDocument(childId(folder, name))
        override fun openRead(id: DocId): InputStream = ParcelFileDescriptor.AutoCloseInputStream(openDescriptor(id, "r"))
    }

    companion object {
        private const val FILE_TYPE = "application/octet-stream"
        private const val LARGE_BYTES = 1L shl 32
        private const val CONNECTION_CHECK_NANOS = 1_000_000_000L
        private const val SETTLE_NANOS = 3_000_000_000L
        private const val SETTLE_STEP_MILLIS = 250L
        private val COLUMNS =
            arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE)

        /** Document IDs are `volume:path`; the root of a volume is `volume:`. */
        internal fun childId(parent: DocId, name: String): DocId =
            DocId(if (parent.value.endsWith(":")) parent.value + name else "${parent.value}/$name")

        internal fun pathOf(id: DocId): String = id.value.substringAfter(':')
        internal fun nameOf(id: DocId): String = pathOf(id).substringAfterLast('/')
        internal fun parentOf(id: DocId): DocId =
            DocId(if ('/' in pathOf(id)) id.value.substringBeforeLast('/') else id.value.substringBefore(':') + ":")

        /** The provider passes some errors on only as text. */
        internal fun errorOf(e: Throwable): DriveError {
            val chain = generateSequence(e) { it.cause }.take(10).toList()
            when (chain.firstNotNullOfOrNull { (it as? ErrnoException)?.errno }) {
                OsConstants.ENOSPC -> return DriveError.FULL
                OsConstants.EFBIG -> return DriveError.FILE_TOO_LARGE
                OsConstants.EROFS -> return DriveError.READ_ONLY
            }
            val text = chain.joinToString { it.message.orEmpty() }
            return when {
                "ENOSPC" in text || "No space left" in text -> DriveError.FULL
                "EFBIG" in text || "File too large" in text -> DriveError.FILE_TOO_LARGE
                "EROFS" in text || "Read-only file system" in text -> DriveError.READ_ONLY
                else -> DriveError.IO
            }
        }

        private fun ParcelFileDescriptor.closeQuietly() = try { close() } catch (_: Exception) { }
    }
}
