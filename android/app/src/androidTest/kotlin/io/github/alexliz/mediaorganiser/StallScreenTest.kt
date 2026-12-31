package io.github.alexliz.mediaorganiser

import android.content.Intent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import io.github.alexliz.mediaorganiser.core.BackupFolder
import io.github.alexliz.mediaorganiser.core.Drive
import io.github.alexliz.mediaorganiser.core.FolderMode
import io.github.alexliz.mediaorganiser.core.fake.FakeDisk
import io.github.alexliz.mediaorganiser.core.fake.FakeDrive
import io.github.alexliz.mediaorganiser.core.fake.FakeFindings
import io.github.alexliz.mediaorganiser.core.fake.FakeListMemory
import io.github.alexliz.mediaorganiser.core.fake.FakePhone
import io.github.alexliz.mediaorganiser.core.fake.Fault
import io.github.alexliz.mediaorganiser.run.ConnectedDrive
import io.github.alexliz.mediaorganiser.run.Journals
import io.github.alexliz.mediaorganiser.run.Problem
import io.github.alexliz.mediaorganiser.run.RunController
import io.github.alexliz.mediaorganiser.run.RunEnvironment
import io.github.alexliz.mediaorganiser.run.RunState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CountDownLatch

/** AC-47 in real time and on the real screen, with a fake drive whose write never returns. Takes over a minute. */
@RunWith(AndroidJUnit4::class)
class StallScreenTest {
    private val ui = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
    private val app = Device.context.applicationContext as MediaOrganiserApp
    private val scope = CoroutineScope(Dispatchers.IO)
    private lateinit var controller: RunController

    private val disk = FakeDisk().also { BackupFolder.locateOrCreate(FakeDrive(it), null) }
    private val phone = FakePhone().apply {
        put("DCIM/a.jpg", "a")
        put("DCIM/b.jpg", "bb")
    }
    private val entered = CountDownLatch(1)
    private val release = CountDownLatch(1)
    private lateinit var drive: FakeDrive

    private inner class BlockingEnvironment : RunEnvironment {
        override val deviceId = "device"
        override val phoneModel = "Test"
        override val folderMode = FolderMode.YEAR_MONTH
        override fun hasFullAccess() = true
        override val notesKey = "stall"
        override fun openDrive(): ConnectedDrive {
            drive = FakeDrive(disk, BackupFolder.NAME)
            drive.fault = { if (it.name == "write" && it.path.endsWith("2.partial")) Fault.Block(entered, release) else null }
            return object : ConnectedDrive, Drive by drive {
                override fun watchConnection() = Unit
                override fun close() = Unit
            }
        }

        override fun isDriveReachable() = true
        override fun phone() = phone
        override val findings = FakeFindings()
        override val lists = FakeListMemory()
        override fun startService() = true.also { controller.onForeground(true) }
        override fun describe(problem: Problem, detail: String?) = problem.name
    }

    private fun appears(text: Int, seconds: Long) =
        ui.wait(Until.findObject(By.text(app.getString(text))), seconds * 1000)

    @Test
    fun waitingMessageThenStopWaiting() {
        Device.allowFullAccess()
        val field = MediaOrganiserApp::class.java.getDeclaredField("controller").apply { isAccessible = true }
        val original = field.get(app)
        val journals = File(app.cacheDir, "stall-journals").apply {
            deleteRecursively()
            mkdirs()
        }
        controller = RunController(BlockingEnvironment(), Journals(journals), scope)
        field.set(app, controller)
        try {
            val intent = Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            app.startActivity(intent)
            controller.scan()
            appears(R.string.start_backup, 10).click()
            entered.await()
            val start = System.nanoTime()
            fun seconds() = (System.nanoTime() - start) / 1_000_000_000

            assertNull("not before 15 seconds", appears(R.string.waiting, 13))
            assertNotNull(appears(R.string.waiting, 6))
            assertTrue("${seconds()}", seconds() in 14..19)
            assertNull("not before 60 seconds", appears(R.string.stop_waiting, 40))
            val stop = appears(R.string.stop_waiting, 10)
            assertTrue("${seconds()}", seconds() in 59..66)
            assertNull("no \"not responding\" dialog", ui.findObject(By.pkg("android").textContains("responding")))
            stop.click()
            assertNotNull(appears(R.string.incomplete, 5))
            assertNotNull(ui.findObject(By.text(app.getString(R.string.stopped_not_responding))))
            assertNull("no eject steps", ui.findObject(By.text(app.getString(R.string.eject_steps))))

            val mutations = drive.mutations
            release.countDown()
            Thread.sleep(500)
            assertEquals("only the blocked write itself", mutations + 1, drive.mutations)
            assertEquals(0, drive.openFiles)
            assertTrue(controller.state.value is RunState.Finished)
        } finally {
            release.countDown()
            field.set(app, original)
            scope.cancel()
        }
    }
}
