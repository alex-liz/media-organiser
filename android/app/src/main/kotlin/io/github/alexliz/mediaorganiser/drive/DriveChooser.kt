package io.github.alexliz.mediaorganiser.drive

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import androidx.core.content.edit
import androidx.core.net.toUri
import io.github.alexliz.mediaorganiser.R
import io.github.alexliz.mediaorganiser.core.BackupException
import io.github.alexliz.mediaorganiser.core.BackupFolder
import io.github.alexliz.mediaorganiser.core.DestinationCheck
import io.github.alexliz.mediaorganiser.core.DocId
import io.github.alexliz.mediaorganiser.core.DriveException
import io.github.alexliz.mediaorganiser.core.Space
import io.github.alexliz.mediaorganiser.core.checkDestination
import io.github.alexliz.mediaorganiser.core.notesKey

/** The one drive the app backs up to. [root] is the backup folder on it. */
data class ChosenDrive(val tree: Uri, val root: DocId, val backupId: String, val name: String) {
    /** The filesystem's ID. MediaStore uses it, in lower case, as the volume name. */
    val volumeId: String get() = root.value.substringBefore(':')
    val notesKey: String get() = notesKey(backupId, root)
    val location: String get() = SafDrive.pathOf(root)
}

sealed interface DriveStatus {
    data object NotConnected : DriveStatus

    /** The drive is there but does not hold the backup that this app knows. */
    data object DifferentBackup : DriveStatus
    data class Problem(val message: String) : DriveStatus
    data class Ready(val space: Space) : DriveStatus
}

/** Checks, remembers and opens the drive that the user picks. */
class DriveChooser(private val context: Context) {
    private val resolver = context.contentResolver
    private val preferences = context.getSharedPreferences("drive", Context.MODE_PRIVATE)

    fun check(tree: Uri): DestinationCheck {
        if (!DocumentsContract.isTreeUri(tree)) return DestinationCheck.UNSUPPORTED
        val shared = context.getSystemService(StorageManager::class.java).storageVolumes.mapNotNull { it.uuid }.toSet()
        return checkDestination(tree.authority, DocumentsContract.getTreeDocumentId(tree), shared)
    }

    fun nameOf(tree: Uri): String {
        val volumeId = DocumentsContract.getTreeDocumentId(tree).substringBefore(':')
        return context.getSystemService(StorageManager::class.java).storageVolumes
            .firstOrNull { it.uuid.equals(volumeId, ignoreCase = true) }?.getDescription(context)
            ?: context.getString(R.string.drive_name, volumeId)
    }

    /**
     * Finds or creates the backup in the picked folder and remembers it instead of the previous drive.
     * Throws [DriveException] or [BackupException]; then the previous drive stays remembered.
     */
    fun choose(tree: Uri): ChosenDrive {
        val picked = DocId(DocumentsContract.getTreeDocumentId(tree))
        val located = SafDrive(resolver, tree, picked, backupId = null).use {
            BackupFolder.locateOrCreate(it, SafDrive.nameOf(picked).ifEmpty { null })
        }
        val chosen = ChosenDrive(tree, located.root, located.backupId, nameOf(tree))
        resolver.takePersistableUriPermission(tree, GRANT)
        val previous = chosen()
        preferences.edit(commit = true) {
            putString(TREE, tree.toString())
            putString(ROOT, chosen.root.value)
            putString(BACKUP_ID, chosen.backupId)
            putString(NAME, chosen.name)
        }
        if (previous != null && previous.tree != tree) {
            try {
                resolver.releasePersistableUriPermission(previous.tree, GRANT)
            } catch (_: SecurityException) {
                // Already gone.
            }
        }
        return chosen
    }

    fun chosen(): ChosenDrive? {
        return ChosenDrive(
            tree = preferences.getString(TREE, null)?.toUri() ?: return null,
            root = DocId(preferences.getString(ROOT, null) ?: return null),
            backupId = preferences.getString(BACKUP_ID, null) ?: return null,
            name = preferences.getString(NAME, null) ?: return null,
        )
    }

    fun open(drive: ChosenDrive) = SafDrive(resolver, drive.tree, drive.root, drive.backupId)

    /** Cheap, and opens no file on the drive. */
    fun isReachable(drive: ChosenDrive): Boolean = open(drive).isReachable()

    /** Reads the backup's ID, so do not call this all the time. */
    fun status(drive: ChosenDrive): DriveStatus {
        val connection = SafDrive(resolver, drive.tree, drive.root, backupId = null)
        if (!connection.isReachable()) {
            // The drive may be there without the backup folder.
            val picked = DocId(DocumentsContract.getTreeDocumentId(drive.tree))
            val folderMissing = picked != drive.root && SafDrive(resolver, drive.tree, picked, null).isReachable()
            return if (folderMissing) DriveStatus.DifferentBackup else DriveStatus.NotConnected
        }
        return try {
            val idFile = BackupFolder.idFile(connection)
            if (idFile == null || BackupFolder.readId(connection) != drive.backupId) DriveStatus.DifferentBackup
            else DriveStatus.Ready(connection.space(idFile.id))
        } catch (e: BackupException) {
            DriveStatus.Problem(e.message.orEmpty())
        } catch (e: DriveException) {
            if (connection.isReachable()) DriveStatus.Problem(e.message.orEmpty()) else DriveStatus.NotConnected
        }
    }

    private companion object {
        const val GRANT = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        const val TREE = "tree"
        const val ROOT = "root"
        const val BACKUP_ID = "backupId"
        const val NAME = "name"
    }
}
