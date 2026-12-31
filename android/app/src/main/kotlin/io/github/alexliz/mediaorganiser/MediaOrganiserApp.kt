package io.github.alexliz.mediaorganiser

import android.annotation.SuppressLint
import android.app.Application
import android.content.Context
import android.os.Build
import android.provider.Settings
import androidx.core.content.edit
import io.github.alexliz.mediaorganiser.core.FindingLog
import io.github.alexliz.mediaorganiser.core.FolderMode
import io.github.alexliz.mediaorganiser.core.deviceIdFor
import io.github.alexliz.mediaorganiser.drive.DriveChooser
import io.github.alexliz.mediaorganiser.phone.MediaStorePhone
import io.github.alexliz.mediaorganiser.phone.PhotoAccess
import io.github.alexliz.mediaorganiser.run.BackupService
import io.github.alexliz.mediaorganiser.run.ConnectedDrive
import io.github.alexliz.mediaorganiser.run.FindingFile
import io.github.alexliz.mediaorganiser.run.Journals
import io.github.alexliz.mediaorganiser.run.ListFiles
import io.github.alexliz.mediaorganiser.run.Problem
import io.github.alexliz.mediaorganiser.run.RunController
import io.github.alexliz.mediaorganiser.run.RunEnvironment
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.io.File

class MediaOrganiserApp : Application() {
    lateinit var chooser: DriveChooser
        private set
    lateinit var controller: RunController
        private set

    private lateinit var findings: FindingLog

    private val preferences by lazy { getSharedPreferences("settings", Context.MODE_PRIVATE) }

    var folderMode: FolderMode
        get() = FolderMode.entries.firstOrNull { it.name == preferences.getString(FOLDER_MODE, null) } ?: FolderMode.YEAR_MONTH
        set(value) = preferences.edit { putString(FOLDER_MODE, value.name) }

    /** Notifications are requested once, at the first scan. */
    var askedForNotifications: Boolean
        get() = preferences.getBoolean(ASKED_NOTIFICATIONS, false)
        set(value) = preferences.edit { putBoolean(ASKED_NOTIFICATIONS, value) }

    override fun onCreate() {
        super.onCreate()
        chooser = DriveChooser(this)
        findings = FindingFile(File(filesDir, "findings.tsv"), onAdded = { controller.badCopyFound() })
        controller = RunController(
            environment = AndroidEnvironment(),
            journals = Journals(filesDir),
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
        )
    }

    // Lint advises against hardware IDs because they can be used for tracking. This one goes only to the user's own
    // drive, as a hash. It survives reinstalling, which a random ID would not, and so saves comparing every file again.
    @SuppressLint("HardwareIds")
    private fun readDeviceId() =
        deviceIdFor(Settings.Secure.getString(contentResolver, Settings.Secure.ANDROID_ID).orEmpty())

    private inner class AndroidEnvironment : RunEnvironment {
        override val deviceId by lazy(::readDeviceId)
        override val phoneModel: String = "${Build.MANUFACTURER} ${Build.MODEL}"
        override val folderMode get() = this@MediaOrganiserApp.folderMode

        override fun hasFullAccess() = PhotoAccess.of(this@MediaOrganiserApp) == PhotoAccess.FULL
        override val notesKey get() = chooser.chosen()?.notesKey
        override fun openDrive(): ConnectedDrive? = chooser.chosen()?.let(chooser::open)
        override fun isDriveReachable() = chooser.chosen()?.let(chooser::isReachable) == true
        override fun phone() = MediaStorePhone(this@MediaOrganiserApp, excludedVolume = chooser.chosen()?.volumeId)
        override val findings get() = this@MediaOrganiserApp.findings
        override val lists by lazy { ListFiles(filesDir) }
        override fun startService() = BackupService.start(this@MediaOrganiserApp)

        override fun describe(problem: Problem, detail: String?): String {
            val advice = getString(R.string.cable_advice)
            return when (problem) {
                Problem.NO_FULL_ACCESS -> getString(R.string.problem_no_access)
                Problem.NO_DRIVE -> getString(R.string.problem_no_drive)
                Problem.DRIVE_GONE -> getString(R.string.problem_drive_gone) + "\n\n" + advice
                Problem.DRIVE_GONE_BEFORE_CHECK -> getString(R.string.problem_drive_gone_check) + "\n\n" + advice
                Problem.DRIVE_READ_ONLY -> getString(R.string.drive_read_only)
                Problem.DRIVE_FULL -> getString(R.string.problem_drive_full)
                Problem.DRIVE_ERROR -> getString(R.string.problem_drive_error, detail.orEmpty()) + "\n\n" + advice
                Problem.DRIVE_NOT_RESPONDING -> getString(R.string.problem_not_responding) + "\n\n" + advice
                Problem.STILL_BLOCKED -> getString(R.string.problem_still_blocked)
                Problem.JOURNAL_NOT_WRITTEN -> getString(R.string.problem_journal)
                Problem.SERVICE_REFUSED -> getString(R.string.problem_service)
                Problem.TIME_LIMIT -> getString(R.string.problem_time_limit)
                Problem.UNEXPECTED -> getString(R.string.problem_unexpected, detail.orEmpty())
            }
        }
    }

    private companion object {
        const val FOLDER_MODE = "folderMode"
        const val ASKED_NOTIFICATIONS = "askedForNotifications"
    }
}
