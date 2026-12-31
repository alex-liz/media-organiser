package io.github.alexliz.mediaorganiser.run

import io.github.alexliz.mediaorganiser.core.BackupChecker
import io.github.alexliz.mediaorganiser.core.BackupException
import io.github.alexliz.mediaorganiser.core.BackupPlan
import io.github.alexliz.mediaorganiser.core.BackupResult
import io.github.alexliz.mediaorganiser.core.Cancellation
import io.github.alexliz.mediaorganiser.core.CancelledException
import io.github.alexliz.mediaorganiser.core.CheckReport
import io.github.alexliz.mediaorganiser.core.Copier
import io.github.alexliz.mediaorganiser.core.CopyListener
import io.github.alexliz.mediaorganiser.core.DateResolver
import io.github.alexliz.mediaorganiser.core.DriveError
import io.github.alexliz.mediaorganiser.core.DriveException
import io.github.alexliz.mediaorganiser.core.FindingLog
import io.github.alexliz.mediaorganiser.core.FindingNotSaved
import io.github.alexliz.mediaorganiser.core.FolderMode
import io.github.alexliz.mediaorganiser.core.ListMemory
import io.github.alexliz.mediaorganiser.core.ListStatus
import io.github.alexliz.mediaorganiser.core.PhoneMedia
import io.github.alexliz.mediaorganiser.core.Planner
import io.github.alexliz.mediaorganiser.core.ScanProgress
import io.github.alexliz.mediaorganiser.core.StopReason
import io.github.alexliz.mediaorganiser.core.remember
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.IOException
import java.time.LocalDate
import java.time.ZoneId
import kotlin.concurrent.thread

sealed interface RunState {
    data object Idle : RunState
    data class Scanning(val progress: ScanProgress, val stall: Stall = Stall.NONE) : RunState
    data class Summary(val plan: BackupPlan) : RunState
    data class Copying(
        val done: Int, val total: Int, val bytesDone: Long, val bytesTotal: Long,
        val current: String, val cancelling: Boolean, val stall: Stall = Stall.NONE,
    ) : RunState

    data class Finished(val result: BackupResult) : RunState
    data class Checking(val bytesDone: Long, val bytesTotal: Long, val stall: Stall = Stall.NONE) : RunState

    /** [lastRunUnfinished]: the last run on this backup was interrupted or not complete. No check can see what it left out. */
    data class Checked(val report: CheckReport, val lastRunUnfinished: Boolean) : RunState
    data class Failed(val message: String) : RunState
}

val RunState.isWorking: Boolean
    get() = this is RunState.Scanning || this is RunState.Copying || this is RunState.Checking

enum class Stall { NONE, WAITING, CAN_ABANDON }

/** Reasons for [RunState.Failed]; the texts are in strings.xml. */
enum class Problem {
    NO_FULL_ACCESS, NO_DRIVE, DRIVE_GONE, DRIVE_GONE_BEFORE_CHECK, DRIVE_READ_ONLY, DRIVE_FULL, DRIVE_ERROR, DRIVE_NOT_RESPONDING, STILL_BLOCKED,
    JOURNAL_NOT_WRITTEN, SERVICE_REFUSED, TIME_LIMIT, UNEXPECTED,
}

/** What [RunController] needs from Android. */
interface RunEnvironment {
    val deviceId: String
    val phoneModel: String
    val folderMode: FolderMode
    fun hasFullAccess(): Boolean

    /** The key for the notes on the chosen backup, also while its drive is not connected. Null if none was chosen. */
    val notesKey: String?

    /** Null if no drive was chosen. The drive only counts as present while it holds the chosen backup. */
    fun openDrive(): ConnectedDrive?
    fun isDriveReachable(): Boolean
    fun phone(): PhoneMedia

    /** The bad copies this phone knows of. A new one has to call [RunController.badCopyFound]. */
    val findings: FindingLog

    /** What this phone remembers of each backup's list. */
    val lists: ListMemory

    /** Asks for the foreground service, which then calls [RunController.onForeground]. False if Android refuses. */
    fun startService(): Boolean
    fun describe(problem: Problem, detail: String? = null): String
}

/** Runs at most one scan, backup or check at a time. One instance per process. */
class RunController(
    private val environment: RunEnvironment,
    private val journals: Journals,
    private val scope: CoroutineScope,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    private val watchMillis: Long = 1_000,
) {
    private val mutableState = MutableStateFlow<RunState>(RunState.Idle)
    val state: StateFlow<RunState> = mutableState.asStateFlow()

    private val mutableNotes = MutableStateFlow(environment.notesKey?.let(journals::notes))

    /** About the chosen backup only. Null if there is none. See [refreshNotes]. */
    val notes: StateFlow<BackupNotes?> = mutableNotes.asStateFlow()

    /** Guards everything below and every change of the state. */
    private val lock = Any()
    private var active: Run? = null
    private var blockedThread: Thread? = null

    private inner class Run(val work: Run.() -> RunState) {
        @Volatile
        var stopRequest: StopReason? = null

        @Volatile
        var drive: MonitoredDrive? = null
        var thread: Thread? = null

        /** The notes on the backup that this run works with. A run that copies takes the key from its plan. */
        @Volatile
        var journal = environment.notesKey?.let(journals::of)
        var journalOpen = false

        /** What to show if the drive never answers. */
        @Volatile
        var whenAbandoned: () -> RunState = { failed(Problem.DRIVE_NOT_RESPONDING) }
        val cancellation = Cancellation { stopRequest != null }

        fun update(change: (RunState) -> RunState) = synchronized(lock) {
            if (active === this) mutableState.value = change(mutableState.value)
        }
    }

    fun scan() = begin(RunState.Scanning(ScanProgress.DriveFiles(0))) { scanDrive() }

    /** Ignored unless [plan] is the one on display and it fits on the drive. */
    fun start(plan: BackupPlan) = synchronized(lock) {
        val shown = mutableState.value as? RunState.Summary
        if (shown?.plan === plan && plan.fits) {
            begin(RunState.Copying(0, plan.newItems, 0, plan.bytesToCopy, "", cancelling = false)) {
                withDrive { drive -> RunState.Finished(copy(plan, drive)) }
            }
        }
    }

    fun check() = begin(RunState.Checking(0, 0)) {
        try {
            checkDrive()
        } catch (e: DriveException) {
            if (e.error == DriveError.GONE) failed(Problem.DRIVE_GONE_BEFORE_CHECK) else throw e
        }
    }

    private fun Run.checkDrive(): RunState {
        return withDrive { drive ->
            val checker = BackupChecker(drive, environment.findings, environment.lists, onProblem = { journal?.problems() })
            fun checked(report: CheckReport) = RunState.Checked(report, journal?.read().isUnfinished)
            whenAbandoned = { checked(checker.snapshot(StopReason.DRIVE_NOT_RESPONDING)) }
            // A drive that drops out and returns must not make a file look damaged.
            drive.watchConnection()
            val report = checker.check(cancellation) { done, total ->
                update { (it as? RunState.Checking)?.copy(bytesDone = done, bytesTotal = total) ?: it }
            }
            checked(report.copy(stopped = finalReason(report.stopped)))
        }
    }

    fun cancel() = cancel(StopReason.CANCELLED)

    fun cancel(reason: StopReason) = synchronized(lock) {
        val run = active ?: return@synchronized
        if (run.stopRequest == null) run.stopRequest = reason
        (mutableState.value as? RunState.Copying)?.let { mutableState.value = it.copy(cancelling = true) }
    }

    /** Gives up on a drive that does not answer. The blocked thread cannot be stopped, but it can do nothing more. */
    fun stopWaiting() = synchronized(lock) {
        val run = active ?: return@synchronized
        if (stallOf(run) != Stall.CAN_ABANDON) return@synchronized
        run.drive?.abandon()
        blockedThread = run.thread
        val result = run.whenAbandoned()
        note(run, result)
        active = null
        mutableState.value = result
    }

    /** Back to Home. Ignored while something is running. */
    fun reset() = synchronized(lock) {
        if (active == null) mutableState.value = RunState.Idle
    }

    /** Called by the service once it is, or cannot be, in the foreground. Only then does work begin. */
    fun onForeground(allowed: Boolean) = synchronized(lock) {
        val run = active ?: return@synchronized
        if (run.thread != null) return@synchronized
        if (!allowed) {
            active = null
            mutableState.value = failed(Problem.SERVICE_REFUSED)
            return@synchronized
        }
        // Its own thread, because a blocked drive call can hold it for ever.
        run.thread = thread(name = "backup") { perform(run) }
        scope.launch { watch(run) }
    }

    private fun begin(initial: RunState, work: Run.() -> RunState) {
        synchronized(lock) {
            if (active != null) return
            if (blockedThread?.isAlive == true) {
                mutableState.value = failed(Problem.STILL_BLOCKED)
                return
            }
            active = Run(work)
            mutableState.value = initial
        }
        if (!environment.startService()) onForeground(allowed = false)
    }

    private fun perform(run: Run) {
        val result = try {
            run.work(run)
        } catch (_: CancelledException) {
            if (run.stopRequest == StopReason.TIME_LIMIT) failed(Problem.TIME_LIMIT) else RunState.Idle
        } catch (e: DriveException) {
            when (e.error) {
                DriveError.GONE -> failed(Problem.DRIVE_GONE)
                DriveError.READ_ONLY -> failed(Problem.DRIVE_READ_ONLY)
                DriveError.FULL -> failed(Problem.DRIVE_FULL)
                else -> failed(Problem.DRIVE_ERROR, e.message)
            }
        } catch (e: BackupException) {
            RunState.Failed(e.message.orEmpty())
        } catch (_: FindingNotSaved) {
            failed(Problem.JOURNAL_NOT_WRITTEN)
        } catch (e: Throwable) {
            // Including OutOfMemoryError: the user must see that the backup did not finish.
            failed(Problem.UNEXPECTED, e.message ?: e.javaClass.simpleName)
        }
        synchronized(lock) {
            if (active !== run) return
            note(run, result)
            active = null
            mutableState.value = result
            if (result is RunState.Summary) scope.launch { watchSummary(result) }
        }
    }

    /** Closes every file on the drive before the state changes. */
    private fun Run.withDrive(action: (MonitoredDrive) -> RunState): RunState {
        val opened = environment.openDrive() ?: return failed(Problem.NO_DRIVE)
        return MonitoredDrive(opened, clock).use {
            drive = it
            action(it)
        }
    }

    private fun Run.scanDrive(): RunState {
        if (!environment.hasFullAccess()) return failed(Problem.NO_FULL_ACCESS)
        return withDrive { drive ->
            drive.watchConnection()
            val planner = Planner(environment.phone(), drive, environment.deviceId, environment.findings, environment.lists)
            val plan = planner.plan(cancellation) { progress ->
                update { (it as? RunState.Scanning)?.copy(progress = progress) ?: it }
            }
            if (!environment.hasFullAccess()) failed(Problem.NO_FULL_ACCESS)
            else if (plan.jobs.isEmpty()) RunState.Finished(copy(plan, drive))
            else RunState.Summary(plan)
        }
    }

    private fun Run.copy(plan: BackupPlan, drive: MonitoredDrive): BackupResult {
        if (!environment.hasFullAccess()) throw BackupException(environment.describe(Problem.NO_FULL_ACCESS))
        val journal = journals.of(plan.notesKey)
        this.journal = journal
        try {
            journal.start(System.currentTimeMillis(), listLost = plan.listStatus == ListStatus.INCOMPLETE)
        } catch (_: IOException) {
            throw BackupException(environment.describe(Problem.JOURNAL_NOT_WRITTEN))
        }
        journalOpen = true
        val zone = ZoneId.systemDefault()
        val copier = Copier(
            environment.phone(), drive, environment.lists, DateResolver(LocalDate.now(zone), zone), environment.folderMode,
            environment.deviceId, environment.phoneModel,
        )
        whenAbandoned = { RunState.Finished(copier.snapshot(plan, StopReason.DRIVE_NOT_RESPONDING)) }
        val result = try {
            drive.watchConnection()
            copier.run(plan, cancellation, listener(this))
        } catch (_: DriveException) {
            copier.snapshot(plan, StopReason.DRIVE_GONE)
        }
        return result.copy(stopped = finalReason(result.stopped), accessStillFull = environment.hasFullAccess())
            .remember(environment.lists)
    }

    private fun listener(run: Run) = object : CopyListener {
        override fun onProgress(done: Int, total: Int, bytesDone: Long, bytesTotal: Long, current: String) = run.update {
            (it as? RunState.Copying)
                ?.copy(done = done, total = total, bytesDone = bytesDone, bytesTotal = bytesTotal, current = current) ?: it
        }
    }

    private fun Run.finalReason(reason: StopReason?) = if (reason == StopReason.CANCELLED) stopRequest else reason

    /** Writes down how the run ended, before the user sees it. */
    private fun note(run: Run, state: RunState) {
        if (run.journalOpen) {
            val result = (state as? RunState.Finished)?.result
            run.journal?.end(System.currentTimeMillis(), result?.isComplete == true, result?.copied ?: 0, result?.notBackedUp ?: 0)
        }
        if ((state as? RunState.Checked)?.report?.hasProblems == true) run.journal?.problems()
        // The user may leave the summary. A run without one has its own note.
        if ((state as? RunState.Summary)?.plan?.listStatus == ListStatus.INCOMPLETE) run.journal?.problems()
        // A scan or check can also have added to the journal while it ran.
        refreshNotes()
    }

    /** Call this when the run has stored a new finding, so that Home knows of it even if the app is killed now. */
    fun badCopyFound() = synchronized(lock) { active?.journal?.problems() }

    /** Call this when another drive was chosen. */
    fun refreshNotes() = synchronized(lock) { mutableNotes.value = environment.notesKey?.let(journals::notes) }

    private suspend fun watch(run: Run) {
        while (synchronized(lock) { active === run }) {
            val stall = stallOf(run)
            run.update {
                when (it) {
                    is RunState.Scanning -> it.copy(stall = stall)
                    is RunState.Copying -> it.copy(stall = stall)
                    is RunState.Checking -> it.copy(stall = stall)
                    else -> it
                }
            }
            delay(watchMillis)
        }
    }

    private fun stallOf(run: Run): Stall {
        val waiting = run.drive?.waitingMillis() ?: 0
        return when {
            waiting >= ABANDON_MILLIS -> Stall.CAN_ABANDON
            waiting >= WAITING_MILLIS -> Stall.WAITING
            else -> Stall.NONE
        }
    }

    /** A plan is only valid for the connection it was made on: the drive can be changed on a computer meanwhile. */
    private suspend fun watchSummary(summary: RunState.Summary) {
        while (mutableState.value === summary) {
            if (!environment.isDriveReachable()) {
                synchronized(lock) {
                    if (mutableState.value === summary) mutableState.value = failed(Problem.DRIVE_GONE)
                }
            }
            delay(SUMMARY_CHECK_MILLIS)
        }
    }

    private fun failed(problem: Problem, detail: String? = null) = RunState.Failed(environment.describe(problem, detail))

    private companion object {
        const val WAITING_MILLIS = 15_000L
        const val ABANDON_MILLIS = 60_000L
        const val SUMMARY_CHECK_MILLIS = 2_000L
    }
}
