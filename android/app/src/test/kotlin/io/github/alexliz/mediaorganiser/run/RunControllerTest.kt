package io.github.alexliz.mediaorganiser.run

import io.github.alexliz.mediaorganiser.core.BackupFolder
import io.github.alexliz.mediaorganiser.core.Drive
import io.github.alexliz.mediaorganiser.core.FolderMode
import io.github.alexliz.mediaorganiser.core.Outcome
import io.github.alexliz.mediaorganiser.core.StopReason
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

    private val disk = FakeDisk()
    private val phone = FakePhone()
    private val journalFile by lazy { folder.root.resolve("last-run.txt") }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var controller: RunController

    @Volatile
    private var time = 0L

    @Volatile
    private var access = true

    @Volatile
    private var reachable = true
    private var allowService = true
    private var delayService = false
    private var fault: (io.github.alexliz.mediaorganiser.core.fake.Call) -> Fault? = { null }
    private lateinit var drive: FakeDrive
    private val journal by lazy { Journal(journalFile) }
    private val findings by lazy { FindingFile(findingsFile, onAdded = journal::problems) }
    private val findingsFile by lazy { folder.root.resolve("findings.tsv") }

    @Volatile
    private var watching = 0

    private inner class FakeEnvironment : RunEnvironment {
        override val deviceId = "device"
        override val phoneModel = "Test"
        override val folderMode = FolderMode.YEAR_MONTH
        override fun hasFullAccess() = access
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
        override fun startService(): Boolean {
            if (allowService && !delayService) controller.onForeground(true)
            return allowService
        }

        override fun describe(problem: Problem, detail: String?) = problem.name
    }

    private fun newController() = RunController(FakeEnvironment(), journal, scope, { time }, watchMillis = 5)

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
        assertNull(controller.lastRun.value)

        controller.start(plan)
        val result = await<RunState.Finished>().result
        assertTrue(result.isComplete)
        assertEquals(listOf("a.jpg", "b.jpg"), stored())
        assertEquals(0, drive.openFiles)
        assertEquals(true, (controller.lastRun.value as LastRun.Ended).complete)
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
        assertEquals(false, (controller.lastRun.value as LastRun.Ended).complete)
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
        assertEquals(LastRun.Interrupted, controller.lastRun.value)
        assertEquals(RunState.Idle, controller.state.value)
        controller.start(scanned())
        await<RunState.Finished>()
        assertTrue(controller.lastRun.value is LastRun.Ended)
        assertEquals(controller.lastRun.value, newController().lastRun.value)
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
        assertEquals(false, (controller.lastRun.value as LastRun.Ended).complete)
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

    private fun lastRun() = controller.lastRun.value as LastRun.Ended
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
            assertTrue("$i, also after a restart", (newController().lastRun.value as LastRun.Ended).problemsSince)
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
        assertTrue((newController().lastRun.value as LastRun.Ended).problemsSince)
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

    private fun lastRunAfterRestart() = newController().lastRun.value as LastRun.Ended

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
            Journal(journalFile), scope, { time }, watchMillis = 5,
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
}
