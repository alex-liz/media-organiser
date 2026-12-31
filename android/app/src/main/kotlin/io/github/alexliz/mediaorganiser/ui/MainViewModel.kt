package io.github.alexliz.mediaorganiser.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.alexliz.mediaorganiser.MediaOrganiserApp
import io.github.alexliz.mediaorganiser.R
import io.github.alexliz.mediaorganiser.core.BackupException
import io.github.alexliz.mediaorganiser.core.DestinationCheck
import io.github.alexliz.mediaorganiser.core.DriveError
import io.github.alexliz.mediaorganiser.core.DriveException
import io.github.alexliz.mediaorganiser.core.FolderMode
import io.github.alexliz.mediaorganiser.drive.ChosenDrive
import io.github.alexliz.mediaorganiser.drive.DriveStatus
import io.github.alexliz.mediaorganiser.phone.PhotoAccess
import io.github.alexliz.mediaorganiser.run.RunState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class HomeState(
    /** Null until it was checked. */
    val access: PhotoAccess? = null,
    val drive: ChosenDrive? = null,
    val status: DriveStatus? = null,
    /** The drive was connected a moment ago, while this screen was open. */
    val justDisconnected: Boolean = false,
    val folderMode: FolderMode = FolderMode.YEAR_MONTH,
    val choosing: Boolean = false,
    /** A picked folder that could be a memory card in the phone, waiting for the user's yes. */
    val toConfirm: Uri? = null,
    val toConfirmName: String = "",
    val message: String? = null,
)

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application as MediaOrganiserApp
    private val chooser get() = app.chooser
    val controller get() = app.controller
    val run = controller.state
    val notes = controller.notes

    private val mutableHome = MutableStateFlow(HomeState(folderMode = app.folderMode))
    val home = mutableHome.asStateFlow()

    /** Runs while Home is visible. */
    suspend fun watchHome() {
        mutableHome.update { it.copy(status = null) }
        while (true) {
            refresh()
            delay(CHECK_MILLIS)
        }
    }

    fun refreshAccess() = mutableHome.update { it.copy(access = PhotoAccess.of(app)) }

    private suspend fun refresh() {
        refreshAccess()
        val before = mutableHome.value
        if (before.choosing || run.value != RunState.Idle) return
        val (drive, status) = withContext(Dispatchers.IO) {
            val drive = chooser.chosen()
            if (drive?.notesKey != notes.value?.key) controller.refreshNotes()
            drive to drive?.let {
                // Reading the backup's ID each time would keep the disk from sleeping.
                val known = before.status is DriveStatus.Ready && before.drive == it && chooser.isReachable(it)
                if (known) before.status else chooser.status(it)
            }
        }
        mutableHome.update {
            if (it.choosing) return@update it
            val gone = status == DriveStatus.NotConnected
            it.copy(
                drive = drive, status = status,
                justDisconnected = gone && (it.justDisconnected || before.status is DriveStatus.Ready),
            )
        }
    }

    fun setFolderMode(mode: FolderMode) {
        app.folderMode = mode
        mutableHome.update { it.copy(folderMode = mode) }
    }

    fun onPicked(tree: Uri) = when (chooser.check(tree)) {
        DestinationCheck.OK -> choose(tree)
        DestinationCheck.ASK_USER ->
            mutableHome.update { it.copy(toConfirm = tree, toConfirmName = chooser.nameOf(tree)) }
        DestinationCheck.IS_PHONE -> show(app.getString(R.string.destination_is_phone))
        DestinationCheck.UNSUPPORTED -> show(app.getString(R.string.destination_unsupported))
    }

    fun answerConfirmation(yes: Boolean) {
        val tree = mutableHome.value.toConfirm
        mutableHome.update { it.copy(toConfirm = null) }
        if (yes && tree != null) choose(tree)
    }

    fun show(message: String) = mutableHome.update { it.copy(message = message) }
    fun dismissMessage() = mutableHome.update { it.copy(message = null) }

    private fun choose(tree: Uri) {
        mutableHome.update { it.copy(choosing = true, message = null) }
        viewModelScope.launch(Dispatchers.IO) {
            val problem = try {
                chooser.choose(tree)
                null
            } catch (e: BackupException) {
                e.message
            } catch (e: DriveException) {
                when (e.error) {
                    DriveError.READ_ONLY -> app.getString(R.string.drive_read_only)
                    DriveError.FULL -> app.getString(R.string.problem_drive_full)
                    DriveError.GONE -> app.getString(R.string.problem_drive_gone)
                    else -> app.getString(R.string.problem_drive_error, e.message)
                }
            } catch (e: RuntimeException) {
                app.getString(R.string.problem_drive_error, e.message ?: e.javaClass.simpleName)
            }
            val drive = chooser.chosen()
            controller.refreshNotes()
            mutableHome.update { it.copy(choosing = false, drive = drive, status = null, justDisconnected = false, message = problem) }
        }
    }

    var askedForNotifications by app::askedForNotifications

    private companion object {
        const val CHECK_MILLIS = 2_000L
    }
}
