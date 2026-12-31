package io.github.alexliz.mediaorganiser.core

import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.UUID

internal const val BUFFER_BYTES = 1 shl 20

internal fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

/** The first 16 hex digits identify a phone in the index without revealing its Android ID. */
fun deviceIdFor(androidId: String): String =
    MessageDigest.getInstance("SHA-256").digest("media-organiser:$androidId".toByteArray()).toHex().take(16)

/** True if the failure says something about the drive as a whole, not about one file. */
internal val DriveError.affectsWholeDrive: Boolean
    get() = this == DriveError.GONE || this == DriveError.FULL || this == DriveError.READ_ONLY

/** Runs a storage call, turning a plain [IOException] from a stream into a [DriveException]. */
internal inline fun <T> onDrive(action: () -> T): T =
    try {
        action()
    } catch (e: IOException) {
        throw DriveException(DriveError.IO, e.message ?: "The drive reported an error.", e)
    }

internal fun Drive.hash(id: DocId, buffer: ByteArray, cancel: Cancellation, onBytes: (Int) -> Unit = {}): String {
    val digest = MessageDigest.getInstance("SHA-256")
    onDrive {
        openRead(id).use { input ->
            while (true) {
                cancel.check()
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
                onBytes(n)
            }
        }
    }
    return digest.digest().toHex()
}

/** The app's own files in the backup folder: section 6 of ARCHITECTURE.md. */
object BackupFolder {
    const val NAME = "Media Organiser Backup"
    const val META = ".media-organiser"
    const val ID_FILE = "backup.txt"
    const val INCOMING = "incoming"
    internal const val RUNS = "runs"
    private const val MAGIC = "media-organiser-backup"
    private const val FORMAT = 1
    private const val MAX_ID_BYTES = 1024
    private const val HIDDEN =
        "$META is a hidden folder inside \"$NAME\". To see hidden files in the Finder on a Mac, press Cmd+Shift+. (Cmd, Shift and the full stop key)."

    class Located(val root: DocId, val backupId: String, val isNew: Boolean)
    internal class Layout(val incoming: DocId, val runs: DocId)

    /**
     * Finds the backup in a folder the user picked, or creates one. The picked folder may be the backup itself,
     * contain it, or be any other folder. [pickedName] is null for the root of a drive.
     */
    fun locateOrCreate(picked: Drive, pickedName: String?): Located {
        readId(picked, picked.root)?.let { return Located(picked.root, it, isNew = false) }
        val root = if (pickedName.equals(NAME, ignoreCase = true)) picked.root else {
            val existing = picked.find(picked.root, NAME)
            if (existing?.isFolder == false) throw BackupException("The drive has a file named \"$NAME\". Rename it and try again.")
            existing?.id ?: createOrReadOnly(picked) { picked.createFolder(picked.root, NAME).id }
        }
        readId(picked, root)?.let { return Located(root, it, isNew = false) }
        return Located(root, createOrReadOnly(picked) { createId(picked, root) }, isNew = true)
    }

    fun idFile(drive: Drive, root: DocId = drive.root): DriveEntry? =
        drive.find(root, META)?.takeIf { it.isFolder }
            ?.let { drive.find(it.id, ID_FILE) }?.takeUnless { it.isFolder }

    /** The backup's ID, or null if there is none. */
    fun readId(drive: Drive, root: DocId = drive.root): String? {
        val file = idFile(drive, root) ?: return null
        val fields = onDrive { drive.openRead(file.id).use { it.readAtMost(MAX_ID_BYTES) } }
            .toString(Charsets.UTF_8).trim().split('\t')
        val format = fields.getOrNull(1)?.toIntOrNull()
        if (fields[0] != MAGIC || format == null) {
            throw BackupException(
                "The file $META/$ID_FILE on the drive is damaged. It is not one of your photos or videos. " +
                    "Delete that one file on a computer, then choose the drive again. $HIDDEN",
            )
        }
        if (format > FORMAT) throw BackupException("This backup was made by a newer version of the app.")
        return fields.getOrNull(2)?.takeIf { it.isNotEmpty() }
    }

    internal fun layout(drive: Drive, root: DocId = drive.root): Layout {
        val meta = folder(drive, root, META)
        return Layout(folder(drive, meta, INCOMING), folder(drive, meta, RUNS))
    }

    internal fun folder(drive: Drive, parent: DocId, name: String): DocId {
        drive.find(parent, name)?.let {
            if (!it.isFolder) throw DriveException(DriveError.NAME_TAKEN, "A file named \"$name\" is in the way.")
            return it.id
        }
        return drive.createFolder(parent, name).id
    }

    /** Deletes what an interrupted run left behind. Files that cannot be deleted are left for the next scan. */
    internal fun cleanIncoming(drive: Drive, layout: Layout) {
        drive.list(layout.incoming).filterNot { it.isFolder || isClutter(it.name) }.forEach {
            try {
                drive.deleteFile(it.id)
            } catch (e: DriveException) {
                if (e.error.affectsWholeDrive) throw e
            }
        }
    }

    class Probe(val space: Space, val refusesLargeFiles: Boolean)

    /** Proves that the drive can be written to, and measures it. */
    internal fun probe(drive: Drive, layout: Layout): Probe = createOrReadOnly(drive) {
        val file = drive.createFile(layout.incoming, "probe-${UUID.randomUUID()}.partial").id
        onDrive { drive.openWrite(file).use { it.sync() } }
        val probe = Probe(drive.space(file), drive.refusesLargeFiles(file))
        drive.deleteFile(file)
        probe
    }

    /** [runFiles] holds the [runNames], to notice later that another run has used the drive. */
    internal class IndexOnDrive(val index: BackupIndex, val runFiles: Set<String>, val list: List<RunFile>)

    /**
     * [logged] holds the findings that the phone knows. Lines that are missing or damaged only cost time. A file that
     * cannot be read now, but perhaps later, is different: meanwhile older records would seem to be the current ones, and
     * a finding would name the wrong one.
     */
    internal fun readIndex(drive: Drive, runs: DocId, logged: Collection<Finding>, cancel: Cancellation): IndexOnDrive {
        val entries = drive.list(runs)
        val files = entries.filter { !it.isFolder && it.name.endsWith(".tsv") && !isClutter(it.name) }.sortedBy { it.name }
        val read = ArrayList<RunFile>()
        val lines = files.map { file ->
            cancel.check()
            val content = try {
                onDrive { drive.openRead(file.id).use { it.readBytes() } }
            } catch (e: DriveException) {
                if (e.error == DriveError.GONE || !drive.isPresent()) throw DriveException(DriveError.GONE, "The drive disconnected.", e)
                throw BackupException(
                    "The file $META/$RUNS/${file.name} on the drive could not be read. It is part of the backup's own " +
                        "list, not one of your photos or videos. Reconnect the drive and try again. If this message stays, " +
                        "delete that one file on a computer, then scan. The app then compares the files themselves, " +
                        "which takes longer. $HIDDEN",
                )
            }
            val sha256 = MessageDigest.getInstance("SHA-256").digest(content).toHex()
            read += RunFile(file.name, content.size.toLong(), sha256, damagedLines = 0)
            val text = content.toString(Charsets.UTF_8)
            text.removeSuffix("\n").split('\n').filterNot { it.isEmpty() && text.isEmpty() }
        }
        val index = BackupIndex.parse(lines, logged)
        val list = read.zip(index.damagedLinesByFile) { file, damaged -> file.copy(damagedLines = damaged) }
        return IndexOnDrive(index, runNames(entries), list)
    }

    /** The names of everything in `runs/`, except for what a computer adds on its own. */
    internal fun runNames(entries: List<DriveEntry>): Set<String> =
        entries.map { it.name }.filterNotTo(HashSet(), ::isClutter)

    private fun createId(drive: Drive, root: DocId): String {
        val layout = layout(drive, root)
        val id = UUID.randomUUID().toString()
        cleanIncoming(drive, layout)
        val content = "$MAGIC\t$FORMAT\t$id\n".toByteArray()
        val file = drive.createFile(layout.incoming, "id.partial")
        onDrive {
            drive.openWrite(file.id).use {
                it.stream.write(content)
                it.sync()
            }
            if (!drive.openRead(file.id).use { it.readAtMost(MAX_ID_BYTES) }.contentEquals(content)) {
                throw DriveException(DriveError.IO, "The drive did not store the data correctly.")
            }
        }
        val renamed = drive.rename(file.id, ID_FILE)
        drive.move(renamed.id, layout.incoming, folder(drive, root, META))
        return id
    }

    private inline fun <T> createOrReadOnly(drive: Drive, action: () -> T): T =
        try {
            action()
        } catch (e: DriveException) {
            if (e.error == DriveError.GONE || !drive.isPresent()) throw DriveException(DriveError.GONE, "The drive disconnected.", e)
            if (e.error == DriveError.FULL) throw e
            throw DriveException(DriveError.READ_ONLY, "This drive is read-only on this phone.", e)
        }

    private fun InputStream.readAtMost(limit: Int): ByteArray {
        val buffer = ByteArray(limit)
        var size = 0
        while (size < limit) {
            val n = read(buffer, size, limit - size)
            if (n < 0) break
            size += n
        }
        return buffer.copyOf(size)
    }
}

/**
 * Files that a computer adds on its own, even next to the app's own files. macOS puts a file `._name` next to each file
 * that it copies to exFAT or FAT32. The app never uses, counts or deletes them. [SafeName] gives no copy such a name.
 */
internal fun isClutter(name: String): Boolean =
    name.equals(".DS_Store", ignoreCase = true) || name.equals("Thumbs.db", ignoreCase = true) || name.startsWith("._")

/** This many drive I/O errors or failed read-backs end a run: the drive or its connection is not reliable. */
internal const val MAX_DRIVE_FAULTS = 3
