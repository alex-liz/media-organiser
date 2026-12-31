package io.github.alexliz.mediaorganiser.run

import io.github.alexliz.mediaorganiser.core.BackupFolder
import io.github.alexliz.mediaorganiser.core.Drive
import io.github.alexliz.mediaorganiser.core.FolderMode
import io.github.alexliz.mediaorganiser.core.ListMemory
import io.github.alexliz.mediaorganiser.core.ListStatus
import io.github.alexliz.mediaorganiser.core.Outcome
import io.github.alexliz.mediaorganiser.core.RunFile
import io.github.alexliz.mediaorganiser.core.StopReason
import io.github.alexliz.mediaorganiser.core.notesKey
import io.github.alexliz.mediaorganiser.core.fake.FakeDisk
import io.github.alexliz.mediaorganiser.core.fake.FakeDrive
import io.github.alexliz.mediaorganiser.core.fake.FakePhone
import io.github.alexliz.mediaorganiser.core.fake.Fault
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout
import java.util.concurrent.CountDownLatch

class RunControllerTest {
    @get:Rule
    val folder = TemporaryFolder()

    @get:Rule
    val timeout: Timeout = Timeout.seconds(30)

    private var disk = FakeDisk()
    private val phone = FakePhone()
    private val chosenKey get() = FakeDrive(disk, BackupFolder.NAME).let { notesKey(BackupFolder.readId(it)!!, it.place) }
    private val journalFile by lazy { Journals(folder.root).file(chosenKey) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var controller: RunController

    @Volatile
    private var time = 0L

    @Volatile
    private var access = true

    @Volatile
    private var reachable = true
    private var allowService = true
    private var afterRemember = {}
    private var delayService = false
    private var fault: (io.github.alexliz.mediaorganiser.core.fake.Call) -> Fault? = { null }
    private lateinit var drive: FakeDrive
    private val findings by lazy { FindingFile(findingsFile, onAdded = { controller.badCopyFound() }) }
    private val findingsFile by lazy { folder.root.resolve("findings.tsv") }

    @Volatile
    private var watching = 0

    private inner class FakeEnvironment : RunEnvironment {
        override val deviceId = "device"
        override val phoneModel = "Test"
        override val folderMode = FolderMode.YEAR_MONTH
        override fun hasFullAccess() = access
        override val notesKey get() = chosenKey
        override fun openDrive(): ConnectedDrive {
            drive = FakeDrive(disk, BackupFolder.NAME).also { it.fault = fault }
            return object : ConnectedDrive, Drive by drive {
                override fun watchConnection() {
                    watching++
                }

                override fun close() = Unit
            }
        }

        override fun isDriveReachable() = reachable
        override fun phone() = phone
        override val findings = this@RunControllerTest.findings
        private val files = ListFiles(folder.root)
        override val lists = object : ListMemory by files {
            override fun remember(key: String, list: List<RunFile>) {
                files.remember(key, list)
                afterRemember()
            }
        }
        override fun startService(): Boolean {
            if (allowService && !delayService) controller.onForeground(true)
            return allowService
        }

        override fun describe(problem: Problem, detail: String?) = problem.name
    }

    private fun newController() = RunController(FakeEnvironment(), Journals(folder.root), scope, { time }, watchMillis = 5)

    @Before
    fun setUp() {
        BackupFolder.locateOrCreate(FakeDrive(disk), null)
        controller = newController()
        phone.put("DCIM/a.jpg", "a")
        phone.put("DCIM/b.jpg", "bb")
    }

    @After
    fun tearDown() = scope.cancel()

    private inline fun <reified T : RunState> await(crossinline condition: (T) -> Boolean = { true }): T {
        while (true) {
            (controller.state.value as? T)?.takeIf { condition(it) }?.let { return it }
            Thread.sleep(2)
        }
    }

    private fun stored() = disk.files().keys.filter { "/.media-organiser/" !in it }.map { it.substringAfterLast('/') }
    private fun scanned() = controller.scan().let { await<RunState.Summary>().plan }

    @Test
    fun `AC-34 nothing is copied before the user confirms the plan on display`() {
        val old = scanned()
        assertEquals(emptyList<String>(), stored())
        controller.reset()
        controller.start(old)
        assertEquals(RunState.Idle, controller.state.value)
        val plan = scanned()
        controller.start(old)
        assertSame(plan, (controller.state.value as RunState.Summary).plan)
        assertEquals(emptyList<String>(), stored())
        assertNull(controller.notes.value?.lastRun)

        controller.start(plan)
        val result = await<RunState.Finished>().result
        assertTrue(result.isComplete)
        assertEquals(listOf("a.jpg", "b.jpg"), stored())
        assertEquals(0, drive.openFiles)
        assertEquals(true, (controller.notes.value?.lastRun as LastRun.Ended).complete)
    }

    @Test
    fun `without new files the summary is skipped`() {
        controller.start(scanned())
        await<RunState.Finished>()
        controller.reset()
        controller.scan()
        assertTrue(await<RunState.Finished>().result.isComplete)
    }

    @Test
    fun `AC-17 a plan that does not fit cannot start`() {
        disk.freeBytes = 1000
        val plan = scanned()
        controller.start(plan)
        assertTrue(controller.state.value is RunState.Summary)
    }

    @Test
    fun `AC-7 and AC-8 without full access nothing is scanned or copied`() {
        access = false
        controller.scan()
        assertEquals(RunState.Failed("NO_FULL_ACCESS"), await<RunState.Failed>())
        access = true
        val plan = scanned()
        access = false
        controller.start(plan)
        assertEquals(RunState.Failed("NO_FULL_ACCESS"), await<RunState.Failed>())
        assertEquals(emptyList<String>(), stored())
    }

    @Test
    fun `AC-35 access withdrawn during the backup makes it incomplete`() {
        val plan = scanned()
        phone.onRead = { access = false }
        controller.start(plan)
        val result = await<RunState.Finished>().result
        assertEquals(2, result.copied)
        assertFalse(result.isComplete)
        assertEquals(false, (controller.notes.value?.lastRun as LastRun.Ended).complete)
    }

    @Test
    fun `a refused service or an unwritable journal starts nothing`() {
        allowService = false
        controller.scan()
        assertEquals(RunState.Failed("SERVICE_REFUSED"), controller.state.value)
        allowService = true
        val plan = scanned()
        assertTrue(journalFile.mkdir())
        controller.start(plan)
        assertEquals(RunState.Failed("JOURNAL_NOT_WRITTEN"), await<RunState.Failed>())
        assertEquals(emptyList<String>(), stored())
    }

    @Test
    fun `AC-37 an interrupted run is noticed at the next launch and starts nothing`() {
        journalFile.writeText("START 123\n")
        controller = newController()
        assertEquals(LastRun.Interrupted, controller.notes.value?.lastRun)
        assertEquals(RunState.Idle, controller.state.value)
        controller.start(scanned())
        await<RunState.Finished>()
        assertTrue(controller.notes.value?.lastRun is LastRun.Ended)
        assertEquals(controller.notes.value?.lastRun, newController().notes.value?.lastRun)
    }

    @Test
    fun `the journal says START while copying`() {
        val plan = scanned()
        var during = ""
        phone.onRead = { during = journalFile.readText() }
        controller.start(plan)
        await<RunState.Finished>()
        assertTrue(during.startsWith("START ") && "END" !in during)
    }

    @Test
    fun `a second start is refused while something runs`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        phone.onRead = {
            entered.countDown()
            release.await()
        }
        controller.start(scanned())
        entered.await()
        controller.scan()
        controller.check()
        controller.reset()
        assertTrue(controller.state.value is RunState.Copying)
        release.countDown()
        assertTrue(await<RunState.Finished>().result.isComplete)
    }

    @Test
    fun `AC-26 and AC-38 cancelling and the time limit give different reasons`() {
        listOf<(RunController) -> Unit>({ it.cancel() }, { it.cancel(StopReason.TIME_LIMIT) })
            .zip(listOf(StopReason.CANCELLED, StopReason.TIME_LIMIT)).forEach { (stop, reason) ->
                val plan = scanned()
                phone.onRead = { stop(controller) }
                controller.start(plan)
                val result = await<RunState.Finished>().result
                assertEquals(reason, result.stopped)
                assertFalse(result.isComplete)
                phone.onRead = {}
                controller.reset()
            }
        delayService = true
        controller.scan()
        controller.cancel()
        controller.onForeground(true)
        await<RunState.Idle>()
    }

    @Test
    fun `AC-43 a drive that disappears ends the run`() {
        val plan = scanned()
        fault = { if (it.name == "write" && it.path.endsWith("2.partial")) Fault.Disappear else null }
        controller.start(plan)
        val result = await<RunState.Finished>().result
        assertEquals(StopReason.DRIVE_GONE, result.stopped)
        assertEquals(1, result.copied)
    }

    @Test
    fun `a summary is dropped when the drive goes away`() {
        scanned()
        reachable = false
        assertEquals(RunState.Failed("DRIVE_GONE"), await<RunState.Failed>())
    }

    @Test
    fun `AC-47 a blocked call is reported, can be abandoned, and changes nothing afterwards`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val plan = scanned()
        fault = { if (it.name == "write" && it.path.endsWith("2.partial")) Fault.Block(entered, release) else null }
        controller.start(plan)
        entered.await()
        time += 14_999
        Thread.sleep(30)
        assertEquals(Stall.NONE, (controller.state.value as RunState.Copying).stall)
        time += 1
        await<RunState.Copying> { it.stall == Stall.WAITING }
        controller.stopWaiting()
        assertTrue("too early to stop", controller.state.value is RunState.Copying)
        time += 45_000
        await<RunState.Copying> { it.stall == Stall.CAN_ABANDON }
        controller.stopWaiting()

        val result = (controller.state.value as RunState.Finished).result
        assertEquals(StopReason.DRIVE_NOT_RESPONDING, result.stopped)
        assertEquals(1, result.copied)
        assertEquals(1, result.items.count { it.outcome == Outcome.NOT_ATTEMPTED })
        assertEquals(false, (controller.notes.value?.lastRun as LastRun.Ended).complete)
        controller.scan()
        assertEquals(RunState.Failed("STILL_BLOCKED"), controller.state.value)

        val blocked = drive
        val calls = blocked.calls.size
        val mutations = blocked.mutations
        release.countDown()
        while (blocked.openFiles > 0) Thread.sleep(2)
        Thread.sleep(50)
        assertEquals("only the blocked write itself", mutations + 1, blocked.mutations)
        assertTrue(blocked.calls.drop(calls).all { it.name == "close" })
        assertEquals(RunState.Failed("STILL_BLOCKED"), controller.state.value)

        fault = { null }
        controller.start(scanned())
        assertTrue(await<RunState.Finished>().result.isComplete)
        assertEquals(setOf("a.jpg", "b.jpg"), stored().toSet())
    }

    @Test
    fun `AC-47 blocked scans and checks can be abandoned too`() {
        controller.start(scanned())
        await<RunState.Finished>()
        for (check in listOf(false, true)) {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            controller.reset()
            fault = { if (it.name == "openRead" && it.path.endsWith(".tsv")) Fault.Block(entered, release) else null }
            if (check) controller.check() else controller.scan()
            entered.await()
            time += 60_000
            while (controller.state.value.isWorking) {
                controller.stopWaiting()
                Thread.sleep(2)
            }
            if (check) assertEquals(StopReason.DRIVE_NOT_RESPONDING, await<RunState.Checked>().report.stopped)
            else assertEquals(RunState.Failed("DRIVE_NOT_RESPONDING"), controller.state.value)
            release.countDown()
            while (drive.openFiles > 0) Thread.sleep(2)
            Thread.sleep(50)
            fault = { null }
        }
        controller.check()
        assertTrue(await<RunState.Checked>().report.allMatch)
    }

    @Test
    fun `AC-41 check reports damage`() {
        controller.start(scanned())
        await<RunState.Finished>()
        disk.loseContents(disk.files().keys.first { it.endsWith("a.jpg") })
        controller.check()
        assertEquals(1, await<RunState.Checked>().report.damaged.size)
    }

    private fun lastRun() = controller.notes.value?.lastRun as LastRun.Ended
    private fun stored(name: String) = disk.files().keys.first { it.endsWith("/$name") }
    private fun checked() = controller.check().let { await<RunState.Checked>().report }.also { controller.reset() }

    private fun backUp() {
        controller.start(scanned())
        assertTrue(await<RunState.Finished>().result.isComplete)
        controller.reset()
    }

    @Test
    fun `AC-67 Home does not call the last backup complete after a check with problems, until a new run ends`() {
        val problems = listOf<() -> Unit>(
            { disk.loseContents(stored("a.jpg")) },
            { disk.delete(stored("b.jpg")) },
            { disk.put(stored("b_1.jpg"), "another size".toByteArray()) },
        )
        backUp()
        assertFalse(lastRun().problemsSince)
        problems.forEachIndexed { i, damage ->
            damage()
            assertTrue(checked().hasProblems)
            assertTrue("$i", lastRun().problemsSince)
            assertTrue("$i, also after a restart", (newController().notes.value?.lastRun as LastRun.Ended).problemsSince)
            backUp()
            assertFalse("$i", lastRun().problemsSince)
        }
    }

    @Test
    fun `AC-67 a check that is cut off after a finding counts too`() {
        backUp()
        disk.loseContents(stored("a.jpg"))
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        fault = { if (it.name == "openRead" && it.path.endsWith("b.jpg")) Fault.Block(entered, release) else null }
        controller.check()
        entered.await()
        // As if the app were killed here.
        assertTrue((newController().notes.value?.lastRun as LastRun.Ended).problemsSince)
        assertEquals(1, FindingFile(findingsFile).all().size)
        time += 60_000
        while (controller.state.value.isWorking) {
            controller.stopWaiting()
            Thread.sleep(2)
        }
        assertEquals(1, await<RunState.Checked>().report.damaged.size)
        assertTrue(lastRun().problemsSince)
        release.countDown()
    }

    /** Starts a check, calls [whileBlocked] when it opens [name], and lets it end. */
    private fun checkBlockedAt(name: String, whileBlocked: () -> Unit) {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        fault = { if (it.name == "openRead" && it.path.endsWith("/$name")) Fault.Block(entered, release) else null }
        controller.check()
        entered.await()
        whileBlocked()
        fault = { null }
        release.countDown()
    }

    private fun lastRunAfterRestart() = newController().notes.value?.lastRun as LastRun.Ended

    @Test
    fun `AC-75 a check that is killed after a missing or resized file counts too`() {
        listOf<() -> Unit>(
            { disk.delete(stored("a.jpg")) },
            { disk.put(stored("a_1.jpg"), "another size".toByteArray()) },
        ).forEachIndexed { i, damage ->
            backUp()
            assertFalse("$i", lastRunAfterRestart().problemsSince)
            damage()
            checkBlockedAt("b.jpg") { assertTrue("$i", lastRunAfterRestart().problemsSince) }
            await<RunState.Checked>()
            controller.reset()
        }
    }

    @Test
    fun `AC-71 a check with only replaced copies leaves no mark on Home`() {
        backUp()
        disk.loseContents(stored("a.jpg"))
        assertEquals(1, checked().damaged.size)
        backUp()
        checkBlockedAt("a_1.jpg") { assertFalse("not while the good copy is still unread", lastRunAfterRestart().problemsSince) }
        val report = await<RunState.Checked>().report
        assertTrue(report.allMatch)
        assertEquals(1, report.replaced.size)
        assertEquals(2, report.checked)
        assertFalse(lastRun().problemsSince)
        assertFalse(lastRunAfterRestart().problemsSince)
        assertFalse("PROBLEMS" in journalFile.readText())
    }

    @Test
    fun `AC-49 a finding survives a restart of the app`() {
        backUp()
        disk.loseContents(stored("a.jpg"))
        assertEquals(1, checked().damaged.size)
        controller = RunController(
            object : RunEnvironment by FakeEnvironment() {
                override val findings = FindingFile(findingsFile)
                override fun startService() = true.also { controller.onForeground(true) }
            },
            Journals(folder.root), scope, { time }, watchMillis = 5,
        )
        val plan = scanned()
        assertEquals(listOf("DCIM/a.jpg"), plan.jobs.map { it.source.path })
        assertEquals(1, plan.damaged.size)
        controller.start(plan)
        assertTrue(await<RunState.Finished>().result.isComplete)
        assertEquals(listOf("a.jpg", "a_1.jpg", "b.jpg"), stored())
    }

    @Test
    fun `AC-53 a finding that cannot be saved is said by a check and stops a scan`() {
        backUp()
        disk.loseContents(stored("a.jpg"))
        val run = disk.files().keys.single { it.endsWith(".tsv") }
        disk.put(run, String(disk.files().getValue(run)).lines().dropLast(2).joinToString("\n", postfix = "\n").toByteArray())
        // Reading a directory fails too, so take it away again for the list to be readable.
        findingsFile.writeText("")
        assertTrue(findingsFile.setReadOnly())
        controller.scan()
        assertEquals(RunState.Failed("JOURNAL_NOT_WRITTEN"), await<RunState.Failed>())
        controller.reset()
        findingsFile.setWritable(true)
        assertEquals("known in this process", 1, scanned().damaged.size)
        controller.reset()
        disk.loseContents(stored("b.jpg"))
        findingsFile.setReadOnly()
        assertEquals(StopReason.FINDING_NOT_SAVED, checked().stopped)
        findingsFile.setWritable(true)
    }

    @Test
    fun `a scan and a check watch the connection from the start`() {
        controller.scan()
        await<RunState.Summary>()
        assertEquals(1, watching)
        controller.start(await<RunState.Summary>().plan)
        await<RunState.Finished>()
        assertEquals(2, watching)
        controller.reset()
        checked()
        assertEquals(3, watching)
    }

    @Test
    fun `AC-61 the final listing can be cancelled, or abandoned when the drive does not answer`() {
        fun lastListing(action: () -> Fault?): (io.github.alexliz.mediaorganiser.core.fake.Call) -> Fault? = {
            if (it.name == "list" && it.path == BackupFolder.NAME && drive.calls.any { c -> c.name == "move" }) action() else null
        }
        val plan = scanned()
        fault = lastListing { controller.cancel(); null }
        controller.start(plan)
        val cancelled = await<RunState.Finished>().result
        assertEquals(StopReason.CANCELLED, cancelled.stopped)
        assertEquals(2, cancelled.copied)
        assertEquals("nothing is left to copy, but it was not checked", 0, lastRun().failed)
        assertFalse(lastRun().complete)
        controller.reset()

        phone.put("DCIM/c.jpg", "ccc")
        fault = { null }
        val second = scanned()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        fault = lastListing { Fault.Block(entered, release) }
        controller.start(second)
        entered.await()
        assertEquals("only the index file, which is not marked as closed normally yet", 1, drive.openFiles)
        time += 60_000
        while (controller.state.value.isWorking) {
            controller.stopWaiting()
            Thread.sleep(2)
        }
        val abandoned = await<RunState.Finished>().result
        assertEquals(StopReason.DRIVE_NOT_RESPONDING, abandoned.stopped)
        assertFalse(abandoned.isComplete)
        val written = drive.mutations
        release.countDown()
        while (drive.openFiles > 0) Thread.sleep(2)
        assertEquals("nothing is written after giving up", written, drive.mutations)
    }

    private fun runFile() = disk.files().keys.filter { it.endsWith(".tsv") }.maxOf { it }
    private fun stateFile() = folder.root.listFiles()!!.single { it.name.startsWith("backup-list-") }

    @Test
    fun `AC-78 a check that misses the newest run file does not match and leaves a mark on Home, until the next backup`() {
        backUp()
        phone.put("DCIM/new.jpg", "newest")
        backUp()
        assertTrue(checked().allMatch)
        disk.delete(runFile())
        disk.delete(stored("new.jpg"))
        checkBlockedAt("a.jpg") { assertTrue("at once, in case the app is killed", lastRunAfterRestart().problemsSince) }
        val report = await<RunState.Checked>().report
        controller.reset()
        assertEquals(ListStatus.INCOMPLETE, report.list)
        assertFalse(report.allMatch)
        assertTrue(lastRun().problemsSince)

        backUp()
        assertFalse(lastRun().problemsSince)
        assertTrue(checked().allMatch)
        assertFalse(lastRun().problemsSince)
    }

    @Test
    fun `AC-80 a check without a readable state does not match, and neither does it call the backup bad`() {
        backUp()
        val whole = stateFile().readText()
        for (spoil in listOf({ stateFile().writeText(whole.dropLast(3)) }, { assertTrue(stateFile().delete()) })) {
            spoil()
            val report = checked()
            assertEquals(ListStatus.UNKNOWN, report.list)
            assertEquals(2, report.checked)
            assertFalse(report.allMatch)
            assertFalse(lastRun().problemsSince)
        }
        // A scan that finds nothing new is enough to know the list again.
        controller.scan()
        assertTrue(await<RunState.Finished>().result.isComplete)
        controller.reset()
        assertTrue(checked().allMatch)
    }

    @Test
    fun `AC-83 the state is saved before the run counts as complete`() {
        backUp()
        phone.put("DCIM/new.jpg", "newest")
        val plan = scanned()
        val state = stateFile()
        val old = state.readText()
        // The journal can still be written, because its file is there already.
        phone.onRead = {
            state.setReadOnly()
            folder.root.setWritable(false)
        }
        try {
            controller.start(plan)
            val result = await<RunState.Finished>().result
            assertEquals(StopReason.LIST_NOT_REMEMBERED, result.stopped)
            assertEquals(3, stored().size)
            assertFalse(result.isComplete)
            assertFalse("nothing claims that it is complete", lastRun().complete)
            assertEquals(old, state.readText())
        } finally {
            folder.root.setWritable(true)
        }
    }

    @Test
    fun `a check that cannot begin because the drive disconnected says to check again, a scan to scan again`() {
        backUp()
        for (call in 1..8) {
            fault = { if (it.number == call) Fault.Disappear else null }
            controller.check()
            assertEquals("call $call", RunState.Failed("DRIVE_GONE_BEFORE_CHECK"), await<RunState.Failed>())
            controller.reset()
        }
        controller.scan()
        assertEquals(RunState.Failed("DRIVE_GONE"), await<RunState.Failed>())
    }

    /** old.jpg is only on the drive, and the drive loses it together with the run file that lists it. */
    private fun loseOldPhoto() {
        backUp()
        phone.put("DCIM/old.jpg", "old photo")
        backUp()
        phone.remove("DCIM/old.jpg")
        disk.delete(runFile())
        disk.delete(stored("old.jpg"))
    }

    private fun scanWithoutNewFiles() = controller.scan().let { await<RunState.Finished>().result }.also { controller.reset() }

    @Test
    fun `AC-88 and AC-89 a scan that repairs a lost list says so, and Home goes on saying it until the next complete run`() {
        loseOldPhoto()
        assertNull(controller.notes.value?.listLostSince)
        var ifKilled = false
        // The remembered state was just replaced, and nobody has seen the result.
        afterRemember = { ifKilled = newController().notes.value?.listLostSince != null }
        val result = scanWithoutNewFiles()
        afterRemember = {}
        assertTrue("the only evidence was erased", ifKilled)
        assertEquals(ListStatus.INCOMPLETE, result.plan.listStatus)
        assertTrue(result.isComplete)
        assertTrue(controller.notes.value?.listLostSince != null)

        assertTrue("the advice still ends clean", checked().allMatch)
        assertTrue(newController().notes.value?.listLostSince != null)

        phone.put("DCIM/new.jpg", "newest")
        val plan = scanned()
        phone.onRead = { controller.cancel() }
        controller.start(plan)
        assertFalse(await<RunState.Finished>().result.isComplete)
        phone.onRead = {}
        assertTrue("not after an incomplete run", controller.notes.value?.listLostSince != null)
        backUp()
        assertNull(controller.notes.value?.listLostSince)
        assertNull(newController().notes.value?.listLostSince)
    }

    @Test
    fun `AC-89 leaving the summary marks Home, and the next scan and check tell it again`() {
        loseOldPhoto()
        phone.put("DCIM/new.jpg", "newest")
        repeat(2) {
            assertEquals(ListStatus.INCOMPLETE, scanned().listStatus)
            controller.reset()
            assertTrue(lastRunAfterRestart().problemsSince)
        }
        assertEquals(ListStatus.INCOMPLETE, checked().list)
        assertEquals(ListStatus.INCOMPLETE, scanned().listStatus)
    }

    @Test
    fun `AC-90 ordinary backups leave no note about the list`() {
        repeat(2) {
            phone.put("DCIM/$it.jpg", "photo $it")
            backUp()
            assertNull(controller.notes.value?.listLostSince)
            assertFalse(lastRun().problemsSince)
        }
    }

    private fun notes() = controller.notes.value

    /** As when the user chooses the drive on Home. */
    private fun choose(chosen: FakeDisk) {
        disk = chosen
        controller.refreshNotes()
    }

    @Test
    fun `AC-94 what happens on one drive changes nothing that Home says about another`() {
        val a = disk
        val b = FakeDisk().also { BackupFolder.locateOrCreate(FakeDrive(it), null) }
        loseOldPhoto()
        assertEquals(ListStatus.INCOMPLETE, checked().list)
        scanWithoutNewFiles()
        disk.loseContents(stored("a.jpg"))
        assertEquals(1, checked().damaged.size)
        val ofA = notes()!!
        assertTrue(ofA.listLostSince != null && lastRun().problemsSince)

        choose(b)
        assertEquals("no last backup on a new drive", BackupNotes(chosenKey, null, null), notes())
        backUp()
        val ofB = notes()!!
        assertTrue(lastRun().complete && !lastRun().problemsSince && ofB.listLostSince == null)
        assertTrue(checked().allMatch)
        assertEquals(ofB, notes())

        choose(a)
        assertEquals("a complete run on B settles nothing on A", ofA, notes())
        assertEquals("also after a restart", ofA, newController().notes.value)
        backUp()
        assertTrue(notes()!!.listLostSince == null && !lastRun().problemsSince)
        choose(b)
        assertEquals(ofB, notes())
        disk.delete(runFile())
        assertEquals(ListStatus.INCOMPLETE, checked().list)
        assertTrue(lastRun().problemsSince)
        choose(a)
        assertFalse(lastRun().problemsSince)
        assertTrue(checked().allMatch)
    }

    @Test
    fun `AC-94 an interrupted run is only shown for its own drive`() {
        val a = disk
        val b = FakeDisk().also { BackupFolder.locateOrCreate(FakeDrive(it), null) }
        Journals(folder.root).of(chosenKey).start(1)
        choose(a)
        assertEquals(LastRun.Interrupted, notes()?.lastRun)
        choose(b)
        assertNull(notes()?.lastRun)
        backUp()
        choose(a)
        assertEquals(LastRun.Interrupted, notes()?.lastRun)
    }

    @Test
    fun `AC-95 a start that is refused because the storage is full loses no note, and the next scan tells the loss again`() {
        loseOldPhoto()
        scanWithoutNewFiles()
        checked()
        val before = notes()
        assertTrue(before?.listLostSince != null)
        val blocker = folder.root.resolve("${journalFile.name}.partial/x").apply { mkdirs() }
        controller.scan()
        assertEquals(RunState.Failed("JOURNAL_NOT_WRITTEN"), await<RunState.Failed>())
        controller.reset()
        assertEquals("not interrupted, and still lost", before, notes())
        assertEquals(before, newController().notes.value)

        disk.delete(runFile())
        controller.scan()
        await<RunState.Failed>()
        controller.reset()
        blocker.parentFile!!.deleteRecursively()
        assertEquals("the evidence is still there", ListStatus.INCOMPLETE, scanWithoutNewFiles().plan.listStatus)
    }

    private fun checkedState() = controller.check().let { await<RunState.Checked>() }.also { controller.reset() }

    @Test
    fun `AC-92 a match after an incomplete or interrupted backup comes with the news that something is left out`() {
        backUp()
        assertFalse(checkedState().lastRunUnfinished)

        phone.put("DCIM/bad.jpg", "cannot be read")
        phone.unreadable += "DCIM/bad.jpg"
        controller.start(scanned())
        assertFalse(await<RunState.Finished>().result.isComplete)
        controller.reset()
        checkedState().let { assertTrue(it.report.allMatch && it.lastRunUnfinished) }

        phone.unreadable.clear()
        backUp()
        checkedState().let { assertTrue(it.report.allMatch && !it.lastRunUnfinished) }

        Journals(folder.root).of(chosenKey).start(1) // killed
        checkedState().let { assertTrue(it.report.allMatch && it.lastRunUnfinished) }
    }

    @Test
    fun `AC-91 the run file of a cancelled run is missed`() {
        backUp()
        phone.put("DCIM/late.jpg", "late")
        phone.put("DCIM/later.jpg", "later")
        val plan = scanned()
        phone.onRead = { if (it.endsWith("later.jpg")) controller.cancel() }
        controller.start(plan)
        val result = await<RunState.Finished>().result
        phone.onRead = {}
        controller.reset()
        assertEquals(StopReason.CANCELLED to 1, result.stopped to result.copied)
        assertTrue(checked().allMatch)
        disk.delete(runFile())
        disk.delete(stored("late.jpg"))
        assertEquals(ListStatus.INCOMPLETE, checked().list)
    }

    /** The result screen names the copied files. If the drive loses them, something has to say so before all is well again. */
    @Test
    fun `photos that a disconnected run reported as copied and the drive then lost are not forgotten`() {
        backUp()
        phone.put("DCIM/late.jpg", "late")
        phone.put("DCIM/later.jpg", "later")
        val plan = scanned()
        fault = { if (it.name == "write" && it.path.endsWith("2.partial")) Fault.Disappear else null }
        controller.start(plan)
        val result = await<RunState.Finished>().result
        controller.reset()
        fault = { null }
        assertEquals(StopReason.DRIVE_GONE to 1, result.stopped to result.copied)
        disk.delete(runFile())
        disk.delete(stored("late.jpg"))
        phone.remove("DCIM/late.jpg") // it was listed under "Copied"

        val next = scanned()
        controller.start(next)
        assertTrue(await<RunState.Finished>().result.isComplete)
        controller.reset()
        val state = checkedState()
        val told = next.listStatus == ListStatus.INCOMPLETE || notes()?.listLostSince != null || state.lastRunUnfinished
        assertTrue("a match, and nothing ever said that late.jpg is gone", told || !state.report.allMatch)
    }

    private fun copiesFile() = folder.root.listFiles()!!.single { it.name.startsWith("copies-") && it.name.endsWith(".tsv") }

    /** late.jpg is shown as copied, then the drive disconnects and loses it together with the run file. */
    private fun loseLate() {
        backUp()
        phone.put("DCIM/late.jpg", "late")
        phone.put("DCIM/later.jpg", "later")
        val plan = scanned()
        fault = { if (it.name == "write" && it.path.endsWith("2.partial")) Fault.Disappear else null }
        controller.start(plan)
        assertEquals(1, await<RunState.Finished>().result.copied)
        controller.reset()
        fault = { null }
        disk.delete(runFile())
        disk.delete(stored("late.jpg"))
    }

    @Test
    fun `AC-96 the loss of a copy of a disconnected run is told like that of a list, also after a restart`() {
        loseLate()
        phone.remove("DCIM/late.jpg")
        controller = newController()
        assertEquals(ListStatus.INCOMPLETE, checked().list)
        val next = scanned()
        assertEquals(ListStatus.INCOMPLETE, next.listStatus)
        controller.start(next)
        assertTrue(await<RunState.Finished>().result.isComplete)
        controller.reset()
        assertTrue("Home still says it", notes()!!.listLostSince != null)
        assertEquals("settled", 0, ListFiles(folder.root).copies(chosenKey).files.size)
        assertTrue(checked().allMatch)
    }

    @Test
    fun `AC-97 no alarm stays if the photo is copied again`() {
        loseLate()
        val next = scanned()
        assertEquals(ListStatus.CONFIRMED, next.listStatus)
        controller.start(next)
        assertTrue(await<RunState.Finished>().result.isComplete)
        controller.reset()
        assertNull(notes()!!.listLostSince)
        assertTrue(checked().allMatch)
    }

    @Test
    fun `AC-98 a copy that cannot be noted stops the backup with that reason`() {
        backUp()
        phone.put("DCIM/late.jpg", "late")
        val plan = scanned()
        val file = copiesFile()
        assertTrue(file.delete() && file.mkdir()) // nothing can be written there
        controller.start(plan)
        val result = await<RunState.Finished>().result
        controller.reset()
        assertEquals(StopReason.COPY_NOT_NOTED to 0, result.stopped to result.copied)
        assertEquals("unreadable is not none", ListStatus.UNKNOWN, checked().list)
        assertTrue(file.delete())
        assertTrue("found on the drive", scanWithoutNewFiles().isComplete)
        assertEquals("the same file, not a second one", 1, stored().count { it.startsWith("late") })
        assertTrue(checked().allMatch)
    }

    @Test
    fun `AC-101 a copied backup folder has its own notes`() {
        val a = disk
        backUp()
        val ofA = notes()
        val b = FakeDisk().also { copy -> a.files().forEach(copy::put) }
        choose(b)
        assertEquals(BackupNotes(chosenKey, null, null), notes())
        assertEquals(ListStatus.UNKNOWN, checked().list)
        assertEquals(ListStatus.UNKNOWN, scanWithoutNewFiles().plan.listStatus)
        assertTrue(checked().allMatch)
        choose(a)
        assertEquals(ofA, notes())
        assertTrue(checked().allMatch)
    }
}
