package io.github.alexliz.mediaorganiser.ui

import android.text.format.DateUtils
import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import io.github.alexliz.mediaorganiser.R
import io.github.alexliz.mediaorganiser.core.BackupPlan
import io.github.alexliz.mediaorganiser.core.BackupResult
import io.github.alexliz.mediaorganiser.core.CheckReport
import io.github.alexliz.mediaorganiser.core.FolderMode
import io.github.alexliz.mediaorganiser.core.ListStatus
import io.github.alexliz.mediaorganiser.core.Outcome
import io.github.alexliz.mediaorganiser.core.ScanProgress
import io.github.alexliz.mediaorganiser.core.StopReason
import io.github.alexliz.mediaorganiser.drive.DriveStatus
import io.github.alexliz.mediaorganiser.phone.PhotoAccess
import io.github.alexliz.mediaorganiser.run.BackupNotes
import io.github.alexliz.mediaorganiser.run.LastRun
import io.github.alexliz.mediaorganiser.run.RunState
import io.github.alexliz.mediaorganiser.run.Stall
import io.github.alexliz.mediaorganiser.run.isWorking

/** What only the activity can do. */
interface ScreenActions {
    fun allowAccess()
    fun openAppSettings()
    fun openStorageSettings()
    fun chooseDrive()
    fun scan()
}

/** Long lists of problems are cut off: the count is always shown. */
private const val MAX_LISTED = 200

/** A check that ended for one of these reasons says nothing about the cable or the drive. */
private val NOT_THE_DRIVE = setOf(StopReason.CANCELLED, StopReason.TIME_LIMIT, StopReason.FINDING_NOT_SAVED)

@Composable
fun MainScreen(viewModel: MainViewModel, actions: ScreenActions, offerSettings: Boolean) {
    val state by viewModel.run.collectAsStateWithLifecycle()
    val controller = viewModel.controller
    BackHandler(enabled = !state.isWorking && state != RunState.Idle, onBack = controller::reset)
    Surface(Modifier.fillMaxSize()) {
        when (val current = state) {
            RunState.Idle -> HomeScreen(viewModel, actions, offerSettings)
            is RunState.Scanning -> ScanningScreen(current, controller::cancel, controller::stopWaiting)
            is RunState.Summary -> SummaryScreen(current.plan, { controller.start(current.plan) }, controller::reset)
            is RunState.Copying -> CopyingScreen(current, controller::cancel, controller::stopWaiting)
            is RunState.Finished -> ResultScreen(current.result, actions::openStorageSettings, controller::reset)
            is RunState.Checking -> CheckingScreen(current, controller::cancel, controller::stopWaiting)
            is RunState.Checked -> CheckedScreen(current.report, current.lastRunUnfinished, actions::openStorageSettings, controller::reset)
            is RunState.Failed -> FailedScreen(current.message, controller::reset)
        }
    }
}

// Home

@Composable
private fun HomeScreen(viewModel: MainViewModel, actions: ScreenActions, offerSettings: Boolean) {
    val home by viewModel.home.collectAsStateWithLifecycle()
    val allNotes by viewModel.notes.collectAsStateWithLifecycle()
    val notes = notesFor(home.drive?.notesKey, home.status, allNotes)
    val lastRun = notes?.lastRun
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle) { lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) { viewModel.watchHome() } }

    Page {
        item { Heading(R.string.app_name) }
        item { Body(R.string.home_intro) }
        if (lastRun == LastRun.Interrupted) item { Warning(stringResource(R.string.interrupted)) }
        (lastRun as? LastRun.Ended)?.takeIf { it.problemsSince }?.let { last ->
            item { Warning(stringResource(R.string.problems_since, dateTime(last.atMillis))) }
        }
        notes?.listLostSince?.let { item { Warning(stringResource(R.string.list_lost_since, dateTime(it))) } }
        item { HomeContent(home, viewModel, actions, offerSettings) }
        (lastRun as? LastRun.Ended)?.takeUnless { it.problemsSince }?.let { last -> item { LastRunText(last) } }
    }
    home.message?.let { message ->
        AlertDialog(
            onDismissRequest = viewModel::dismissMessage,
            text = { Text(message) },
            confirmButton = { TextButton(viewModel::dismissMessage) { Text(stringResource(R.string.ok)) } },
        )
    }
    if (home.toConfirm != null) {
        AlertDialog(
            onDismissRequest = { viewModel.answerConfirmation(false) },
            title = { Text(stringResource(R.string.confirm_title)) },
            text = { Text(stringResource(R.string.confirm_text, home.toConfirmName)) },
            confirmButton = { TextButton({ viewModel.answerConfirmation(true) }) { Text(stringResource(R.string.yes)) } },
            dismissButton = { TextButton({ viewModel.answerConfirmation(false) }) { Text(stringResource(R.string.no)) } },
        )
    }
}

/** Never what belongs to another backup than the chosen one, also not while the choice changes. */
internal fun notesFor(chosenKey: String?, status: DriveStatus?, notes: BackupNotes?): BackupNotes? =
    notes?.takeIf { it.key == chosenKey && status != DriveStatus.DifferentBackup }

@Composable
private fun HomeContent(home: HomeState, viewModel: MainViewModel, actions: ScreenActions, offerSettings: Boolean) {
    val drive = home.drive
    when {
        home.access == null -> Unit
        home.access != PhotoAccess.FULL -> AccessCard(home.access, actions, offerSettings)
        home.choosing -> Working(R.string.preparing_drive)
        drive == null -> Section(R.string.no_drive_title) {
            Body(R.string.no_drive_text)
            MainButton(R.string.choose_drive, actions::chooseDrive)
            DriveHelp()
        }
        else -> when (val status = home.status) {
            null -> Working(R.string.checking_drive)
            DriveStatus.NotConnected -> Section {
                if (home.justDisconnected) Text(stringResource(R.string.no_longer_connected), style = MaterialTheme.typography.titleMedium)
                Text(stringResource(R.string.not_connected, drive.name))
                OtherButton(R.string.choose_another, actions::chooseDrive)
                DriveHelp()
            }
            DriveStatus.DifferentBackup -> Section {
                Warning(stringResource(R.string.different_backup))
                MainButton(R.string.choose_drive, actions::chooseDrive)
            }
            is DriveStatus.Problem -> Section {
                Warning(status.message)
                MainButton(R.string.choose_drive, actions::chooseDrive)
            }
            is DriveStatus.Ready -> Section {
                Text(
                    stringResource(R.string.ready_title, drive.name),
                    Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium,
                )
                Text(stringResource(R.string.ready_location, drive.location))
                Text(stringResource(R.string.ready_free, bytes(status.space.freeBytes)))
                FolderModes(home.folderMode, viewModel::setFolderMode)
                MainButton(R.string.scan, actions::scan)
                OtherButton(R.string.check_backup, viewModel.controller::check)
                Small(stringResource(R.string.check_hint))
                TextButton(actions::chooseDrive) { Text(stringResource(R.string.choose_another)) }
            }
        }
    }
}

@Composable
private fun AccessCard(access: PhotoAccess, actions: ScreenActions, offerSettings: Boolean) = Section(R.string.access_title) {
    Body(
        when (access) {
            PhotoAccess.SELECTED -> R.string.access_selected
            PhotoAccess.INCOMPLETE -> R.string.access_incomplete
            else -> R.string.access_none
        },
    )
    MainButton(R.string.allow_access, actions::allowAccess)
    if (offerSettings) {
        Body(R.string.access_settings)
        OtherButton(R.string.open_settings, actions::openAppSettings)
    }
}

@Composable
private fun DriveHelp() {
    var open by rememberSaveable { mutableStateOf(false) }
    TextButton({ open = !open }) { Text(stringResource(R.string.not_listed)) }
    if (open) Body(R.string.not_listed_help)
}

@Composable
private fun FolderModes(selected: FolderMode, onSelect: (FolderMode) -> Unit) = Column(Modifier.selectableGroup()) {
    Text(stringResource(R.string.folder_mode))
    FolderMode.entries.forEach { mode ->
        Row(
            Modifier.fillMaxWidth()
                .selectable(mode == selected, role = Role.RadioButton) { onSelect(mode) }
                .padding(vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RadioButton(selected = mode == selected, onClick = null)
            Text(
                stringResource(
                    when (mode) {
                        FolderMode.YEAR -> R.string.mode_year
                        FolderMode.YEAR_MONTH -> R.string.mode_month
                        FolderMode.YEAR_MONTH_DAY -> R.string.mode_day
                    },
                ),
            )
        }
    }
}

@Composable
private fun LastRunText(last: LastRun.Ended) {
    val time = dateTime(last.atMillis)
    Small(
        when {
            last.complete -> stringResource(R.string.last_complete, time, last.copied)
            last.failed == 0 -> stringResource(R.string.last_incomplete_no_count, time, last.copied)
            else -> stringResource(R.string.last_incomplete, time, last.copied, last.failed)
        },
    )
}

// Working

@Composable
fun ScanningScreen(state: RunState.Scanning, onCancel: () -> Unit, onStopWaiting: () -> Unit) = Page {
    item { Heading(R.string.scanning_title) }
    item {
        when (val progress = state.progress) {
            is ScanProgress.Phone -> Text(stringResource(R.string.scanning_phone, progress.found))
            is ScanProgress.DriveFiles -> Text(stringResource(R.string.scanning_drive, progress.found))
            is ScanProgress.Comparing -> {
                val total = progress.bytesTotal
                Text(
                    if (total == null) bytes(progress.bytesDone)
                    else stringResource(R.string.scanning_comparing, bytes(progress.bytesDone), bytes(total)),
                )
                Small(stringResource(R.string.scanning_comparing_hint))
            }
        }
    }
    item {
        val comparing = state.progress as? ScanProgress.Comparing
        Progress(comparing?.bytesDone ?: 0, comparing?.bytesTotal ?: 0)
    }
    stall(state.stall, onStopWaiting)
    item { OtherButton(R.string.cancel, onCancel) }
}

@Composable
fun CopyingScreen(state: RunState.Copying, onCancel: () -> Unit, onStopWaiting: () -> Unit) = Page {
    item { Heading(R.string.copying_title) }
    item { Text(stringResource(R.string.files_of, state.done, state.total), style = MaterialTheme.typography.titleLarge) }
    item { Progress(state.bytesDone, state.bytesTotal) }
    item { Text(stringResource(R.string.bytes_of, bytes(state.bytesDone), bytes(state.bytesTotal))) }
    // Every file is done, and the backup is listed once more.
    item { if (state.total > 0 && state.done == state.total) Body(R.string.copying_last_look) else Small(state.current) }
    item { Text(stringResource(R.string.do_not_unplug), style = MaterialTheme.typography.titleMedium) }
    stall(state.stall, onStopWaiting)
    item {
        if (state.cancelling) OtherButton(R.string.cancelling, onClick = {}, enabled = false)
        else OtherButton(R.string.cancel, onCancel)
    }
}

@Composable
fun CheckingScreen(state: RunState.Checking, onCancel: () -> Unit, onStopWaiting: () -> Unit) = Page {
    item { Heading(R.string.checking_title) }
    item { Progress(state.bytesDone, state.bytesTotal) }
    item { Text(stringResource(R.string.bytes_of, bytes(state.bytesDone), bytes(state.bytesTotal))) }
    item { Text(stringResource(R.string.do_not_unplug), style = MaterialTheme.typography.titleMedium) }
    stall(state.stall, onStopWaiting)
    item { OtherButton(R.string.cancel, onCancel) }
}

private fun LazyListScope.stall(stall: Stall, onStopWaiting: () -> Unit) {
    if (stall == Stall.NONE) return
    item {
        Section {
            Warning(stringResource(R.string.waiting))
            if (stall == Stall.CAN_ABANDON) {
                Body(R.string.waiting_long)
                Body(R.string.cable_advice)
                MainButton(R.string.stop_waiting, onStopWaiting)
            }
        }
    }
}

// Summary and result

@Composable
fun SummaryScreen(plan: BackupPlan, onStart: () -> Unit, onBack: () -> Unit) = Page {
    item { Heading(R.string.summary_title) }
    item {
        Section {
            Text(stringResource(R.string.summary_new, plan.newItems, bytes(plan.bytesToCopy)), style = MaterialTheme.typography.titleLarge)
            Text(stringResource(R.string.summary_present, plan.alreadyBackedUp))
            val duplicates = plan.newItems - plan.jobs.size
            if (duplicates > 0) Text(stringResource(R.string.summary_duplicates, duplicates))
            if (plan.fits) Text(stringResource(R.string.summary_space, bytes(plan.bytesNeeded), bytes(plan.space.freeBytes)))
        }
    }
    if (!plan.fits) {
        item { Warning(stringResource(R.string.summary_no_space, bytes(plan.bytesNeeded), bytes(plan.space.freeBytes))) }
    }
    listNotes(plan, compared = plan.allIssues.isEmpty() && plan.tooLarge.isEmpty())
    planProblems(plan)
    item {
        Section(R.string.volumes) {
            plan.listing.items.groupingBy { it.volume }.eachCount().forEach { (volume, count) ->
                Text(
                    if (volume == "external_primary") stringResource(R.string.volume_primary, count)
                    else stringResource(R.string.volume_other, volume.uppercase(), count),
                )
            }
        }
    }
    item { NotIncluded(plan) }
    item { MainButton(R.string.start_backup, onStart, enabled = plan.fits) }
    item { OtherButton(R.string.back, onBack) }
}

@Composable
fun ResultScreen(result: BackupResult, onStorageSettings: () -> Unit, onDone: () -> Unit) {
    val plan = result.plan
    val failed = remember(result) { result.items.filter { it.outcome == Outcome.FAILED } }
    val notAttempted = remember(result) { result.items.count { it.outcome == Outcome.NOT_ATTEMPTED } }
    // Duplicates share one copy, so list each copy once.
    val copies = remember(result) { result.items.filter { it.outcome == Outcome.COPIED }.distinctBy { it.drivePath } }
    Page {
        item {
            when {
                result.isComplete -> Headline(
                    stringResource(R.string.complete, plan.alreadyBackedUp + result.copied, dateTime(plan.scannedAtMillis)),
                )
                result.stopped == StopReason.DRIVE_GONE -> {
                    Headline(stringResource(R.string.disconnected, result.copied, plan.newItems))
                    Body(R.string.cable_advice)
                }
                else -> {
                    Heading(R.string.incomplete)
                    Text(reason(result))
                    if (result.notBackedUp > 0) Text(stringResource(R.string.incomplete_count, result.notBackedUp))
                    if (result.stopped == StopReason.DRIVE_FAULTY || result.stopped == StopReason.DRIVE_NOT_RESPONDING) {
                        Body(R.string.cable_advice)
                    }
                }
            }
        }
        if (!result.isComplete) item { Warning(stringResource(R.string.incomplete_keep)) }
        listNotes(plan, compared = result.isComplete)
        if (result.isComplete) item { Body(R.string.complete_note) }
        if (failed.isNotEmpty()) {
            problemList(R.string.failed_title, failed.size, failed.map { it.item.path to it.message })
        }
        if (notAttempted > 0) item { Text(stringResource(R.string.not_attempted, notAttempted)) }
        planProblems(plan)
        if (result.canEject) ejectSteps(onStorageSettings)
        item { NotIncluded(plan) }
        item { MainButton(R.string.done, onDone) }
        item {
            Text(stringResource(R.string.copied_title, copies.size, bytes(result.bytesCopied)), style = MaterialTheme.typography.titleMedium)
        }
        items(copies) { Small(stringResource(R.string.copied_item, it.item.path, it.drivePath.orEmpty())) }
    }
}

/** Eject steps only make sense if the drive is still connected and answers. */
private val BackupResult.canEject get() = stopped.canEject

private val StopReason?.canEject get() = this != StopReason.DRIVE_GONE && this != StopReason.DRIVE_NOT_RESPONDING

@Composable
private fun reason(result: BackupResult): String = stringResource(
    when (result.stopped) {
        StopReason.CANCELLED -> R.string.stopped_cancelled
        StopReason.DRIVE_FULL -> R.string.stopped_full
        StopReason.DRIVE_READ_ONLY -> R.string.stopped_read_only
        StopReason.DRIVE_FAULTY -> R.string.stopped_faulty
        StopReason.DRIVE_NOT_RESPONDING -> R.string.stopped_not_responding
        StopReason.INDEX_NOT_SAVED -> R.string.stopped_index
        StopReason.TIME_LIMIT -> R.string.stopped_time
        StopReason.BACKUP_CHANGED -> R.string.stopped_changed
        StopReason.FINDING_NOT_SAVED -> R.string.stopped_finding
        StopReason.LIST_NOT_REMEMBERED -> R.string.stopped_list
        StopReason.COPY_NOT_NOTED -> R.string.stopped_note
        StopReason.DRIVE_GONE, null -> if (result.accessStillFull) R.string.incomplete_some else R.string.stopped_access
    },
)

/** What a scan says about the backup's own list. [compared]: nothing that Android listed on the phone was left out. */
internal fun listNotes(status: ListStatus, driveHasList: Boolean, compared: Boolean): List<Int> = when (status) {
    ListStatus.INCOMPLETE -> listOfNotNull(R.string.list_lost, R.string.list_lost_compared.takeIf { compared })
    ListStatus.UNKNOWN -> if (driveHasList) listOf(R.string.list_unknown) else emptyList()
    ListStatus.CONFIRMED -> emptyList()
}

private fun LazyListScope.listNotes(plan: BackupPlan, compared: Boolean) {
    val notes = listNotes(plan.listStatus, plan.list.isNotEmpty() || !plan.notesReadable, compared)
    if (notes.isEmpty()) return
    item {
        val text = notes.map { stringResource(it) }.joinToString("\n")
        if (plan.listStatus == ListStatus.INCOMPLETE) Warning(text) else Small(text)
    }
}

private fun LazyListScope.planProblems(plan: BackupPlan) {
    if (plan.allIssues.isNotEmpty()) {
        problemList(R.string.issues_title, plan.allIssues.size, plan.allIssues.map { it.path to it.message })
    }
    if (plan.tooLarge.isNotEmpty()) problemList(R.string.too_large, plan.tooLarge.size, plan.tooLarge.map { it.path to null })
    if (plan.damaged.isNotEmpty()) {
        problemList(R.string.damaged_title, plan.damaged.size, plan.damaged.map { it to null }, R.string.damaged_text)
    }
}

private fun LazyListScope.problemList(
    @StringRes title: Int,
    count: Int,
    entries: List<Pair<String, String?>>,
    @StringRes explanation: Int? = null,
) {
    item { Warning(stringResource(title, count) + explanation?.let { "\n" + stringResource(it) }.orEmpty()) }
    items(entries.take(MAX_LISTED)) { (path, message) ->
        Small(if (message == null) path else stringResource(R.string.path_and_message, path, message))
    }
    if (count > MAX_LISTED) item { Small(stringResource(R.string.and_more, count - MAX_LISTED)) }
}

@Composable
private fun NotIncluded(plan: BackupPlan) = Column {
    Small(stringResource(R.string.not_included, plan.listing.binned?.toString() ?: stringResource(R.string.unknown_count)))
    if (plan.empty.isNotEmpty()) Small(stringResource(R.string.empty_files, plan.empty.size))
    plan.listing.pending?.takeIf { it > 0 }?.let { Small(stringResource(R.string.pending_files, it)) }
}

private fun LazyListScope.ejectSteps(onStorageSettings: () -> Unit) = item {
    Section {
        Body(R.string.eject_steps)
        OtherButton(R.string.open_storage_settings, onStorageSettings)
    }
}

// Check backup

/**
 * What to do after a check that proves too little to delete photos. A scan is never enough: it does not see damage that
 * leaves the size of a file unchanged.
 */
internal fun checkAdvice(report: CheckReport): List<Int> = buildList {
    if (report.stopped != null) add(R.string.check_not_whole)
    val list = when (report.list) {
        ListStatus.INCOMPLETE -> R.string.check_list_incomplete
        ListStatus.UNKNOWN -> R.string.check_list_unknown
        ListStatus.CONFIRMED, null -> null
    }
    if (list != null) add(list)
    // If the result could not be saved, a backup must wait: the reason shown says so.
    val repair = (report.hasBadCopies || list != null) && report.stopped != StopReason.FINDING_NOT_SAVED
    if (repair) add(R.string.check_repair)
    if (report.hasBadCopies) add(if (report.stopped == null) R.string.check_advice else R.string.check_listed_again)
    else if (list != null && report.stopped == null) add(R.string.check_list_advice)
    if (list != null && repair) add(R.string.check_list_not_on_phone)
}

@Composable
fun CheckedScreen(report: CheckReport, lastRunUnfinished: Boolean, onStorageSettings: () -> Unit, onDone: () -> Unit) = Page {
    item {
        when {
            report.allMatch -> {
                Headline(stringResource(R.string.check_match, report.checked))
                // Part of the headline, so that nobody takes the match for more than it is.
                if (lastRunUnfinished) Warning(stringResource(R.string.check_match_unfinished))
            }
            report.stopped != null -> {
                Heading(R.string.check_stopped)
                Body(
                    when (report.stopped) {
                        StopReason.CANCELLED -> R.string.check_cancelled
                        StopReason.TIME_LIMIT -> R.string.check_time
                        StopReason.DRIVE_FAULTY -> R.string.stopped_faulty
                        StopReason.DRIVE_NOT_RESPONDING -> R.string.stopped_not_responding
                        StopReason.FINDING_NOT_SAVED -> R.string.stopped_finding
                        else -> R.string.check_gone
                    },
                )
                if (report.stopped !in NOT_THE_DRIVE) Body(R.string.cable_advice)
                Text(stringResource(R.string.check_checked, report.checked))
            }
            else -> {
                Heading(if (report.hasProblems) R.string.check_problems else R.string.check_unconfirmed)
                Text(stringResource(R.string.check_checked, report.checked))
            }
        }
    }
    val overwritten = report.overwritten.isNotEmpty()
    if (overwritten && report.allMatch) item { Overwritten(report.overwritten) }
    if (report.allMatch) item { Body(R.string.check_match_text) }
    // Before the lists, which can be long.
    items(checkAdvice(report)) { Body(it) }
    listOf(
        Triple(R.string.check_damaged, report.damaged, R.string.check_damaged_text),
        Triple(R.string.check_missing, report.missing, R.string.check_missing_text),
        Triple(R.string.check_unreadable, report.unreadable, R.string.check_unreadable_text),
    ).filter { it.second.isNotEmpty() }.forEach { (title, paths, explanation) ->
        problemList(title, paths.size, paths.map { it to null }, explanation)
    }
    // Below everything that needs attention.
    if (overwritten && !report.allMatch) item { Overwritten(report.overwritten) }
    if (report.replaced.isNotEmpty()) {
        item { Small(stringResource(R.string.check_replaced, report.replaced.size)) }
        items(report.replaced.take(MAX_LISTED)) { Small(it) }
        if (report.replaced.size > MAX_LISTED) item { Small(stringResource(R.string.and_more, report.replaced.size - MAX_LISTED)) }
    }
    if (report.stopped.canEject) ejectSteps(onStorageSettings)
    item { MainButton(R.string.done, onDone) }
}

/** To know, not a problem: so not in the colour of a warning. */
@Composable
private fun Overwritten(paths: List<String>) = Section {
    Text(stringResource(R.string.check_overwritten, paths.size), style = MaterialTheme.typography.titleMedium)
    paths.take(MAX_LISTED).forEach { Small(it) }
    if (paths.size > MAX_LISTED) Small(stringResource(R.string.and_more, paths.size - MAX_LISTED))
    Body(R.string.check_overwritten_text)
}

@Composable
fun FailedScreen(message: String, onBack: () -> Unit) = Page {
    item { Heading(R.string.failed_heading) }
    item { Text(message) }
    item { MainButton(R.string.back, onBack) }
}

// Shared pieces

@Composable
private fun Page(content: LazyListScope.() -> Unit) {
    val insets = WindowInsets.safeDrawing.asPaddingValues()
    LazyColumn(
        Modifier.fillMaxSize().padding(insets),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
        content = content,
    )
}

@Composable
private fun Section(@StringRes title: Int? = null, content: @Composable ColumnScope.() -> Unit) = Card(Modifier.fillMaxWidth()) {
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (title != null) {
            Text(stringResource(title), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
        }
        content()
    }
}

@Composable
private fun Heading(@StringRes text: Int) = Headline(stringResource(text))

@Composable
private fun Headline(text: String) =
    Text(text, Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineSmall)

@Composable
private fun Body(@StringRes text: Int) = Text(stringResource(text))

@Composable
private fun Small(text: String) =
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

@Composable
private fun Warning(text: String) = Card(
    Modifier.fillMaxWidth(),
    colors = CardDefaults.cardColors(
        containerColor = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer,
    ),
) { Text(text, Modifier.padding(16.dp)) }

@Composable
private fun Working(@StringRes text: Int) = Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
    Body(text)
    Progress(0, 0)
}

@Composable
private fun Progress(done: Long, total: Long) =
    if (total <= 0) LinearProgressIndicator(Modifier.fillMaxWidth())
    else LinearProgressIndicator({ (done.toFloat() / total).coerceIn(0f, 1f) }, Modifier.fillMaxWidth())

@Composable
private fun MainButton(@StringRes text: Int, onClick: () -> Unit, enabled: Boolean = true) =
    Button(onClick, Modifier.fillMaxWidth(), enabled) { Text(stringResource(text)) }

@Composable
private fun OtherButton(@StringRes text: Int, onClick: () -> Unit, enabled: Boolean = true) =
    OutlinedButton(onClick, Modifier.fillMaxWidth(), enabled) { Text(stringResource(text)) }

@Composable
private fun bytes(count: Long): String = Formatter.formatFileSize(LocalContext.current, count)

@Composable
private fun dateTime(millis: Long): String = DateUtils.formatDateTime(
    LocalContext.current, millis,
    DateUtils.FORMAT_NUMERIC_DATE or DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_YEAR or DateUtils.FORMAT_SHOW_TIME,
)
