package io.github.alexliz.mediaorganiser

import android.system.ErrnoException
import android.system.Os
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.alexliz.mediaorganiser.core.BackupFolder
import io.github.alexliz.mediaorganiser.core.DocId
import io.github.alexliz.mediaorganiser.core.DriveEntry
import io.github.alexliz.mediaorganiser.core.DriveError
import io.github.alexliz.mediaorganiser.core.DriveException
import io.github.alexliz.mediaorganiser.drive.ChosenDrive
import io.github.alexliz.mediaorganiser.drive.DriveChooser
import io.github.alexliz.mediaorganiser.drive.DriveStatus
import io.github.alexliz.mediaorganiser.drive.SafDrive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * The promises of the Drive interface, on a real volume. Choose a drive in the app first: a folder grant cannot be
 * given by a test. For the emulator's virtual disk only: files are cleaned up with shell commands.
 */
@RunWith(AndroidJUnit4::class)
class SafDriveTest {
    private lateinit var chosen: ChosenDrive
    private lateinit var drive: SafDrive
    private var incoming = DocId("")
    private var target = DocId("")
    private val volume get() = "/storage/${chosen.root.value.substringBefore(':')}"

    @Before
    fun setUp() {
        val chooser = DriveChooser(Device.context)
        assumeTrue("choose a drive in the app first", chooser.chosen()?.let(chooser::status) is DriveStatus.Ready)
        chosen = chooser.chosen()!!
        drive = chooser.open(chosen)
        val meta = drive.find(drive.root, BackupFolder.META)!!
        incoming = drive.find(meta.id, BackupFolder.INCOMING)!!.id
        target = drive.createFolder(drive.root, FOLDER).id
    }

    @After
    fun tearDown() {
        if (!::drive.isInitialized) return
        drive.close()
        val open = openFiles()
        // The command is not run by a shell, so there are no quotes; no pattern may contain a space.
        listOf("*/$FOLDER*", "*/.media-organiser/incoming/*").forEach { Device.shell("find $volume -path $it -delete") }
        assertEquals("AC-40: files left open on the drive", emptyList<String>(), open)
    }

    private fun openFiles() = File("/proc/self/fd").listFiles().orEmpty().mapNotNull {
        try { Os.readlink(it.path) } catch (_: ErrnoException) { null }
    }.filter { volume in it || "/media_rw/" in it }

    private fun file(name: String, content: String = name): DriveEntry = drive.createFile(incoming, name).also { file ->
        drive.openWrite(file.id).use {
            it.stream.write(content.toByteArray())
            it.sync()
        }
    }

    private fun read(id: DocId) = drive.openRead(id).use { it.readBytes() }.toString(Charsets.UTF_8)
    private fun errorOf(action: () -> Unit) = assertThrows(DriveException::class.java) { action() }.error

    @Test
    fun writesRenamesMovesAndFinds() {
        val created = file("1.partial", "content")
        assertEquals("content", read(created.id))
        val renamed = drive.rename(created.id, "photo.jpg")
        assertEquals("photo.jpg", renamed.name)
        assertNull(drive.find(incoming, "1.partial"))
        drive.move(renamed.id, incoming, target)
        assertNull(drive.find(incoming, "photo.jpg"))
        val placed = drive.find(target, "PHOTO.jpg")
        assertEquals("case is ignored", 7L, placed?.size)
        assertEquals("content", read(drive.list(target).single().id))
        assertTrue(drive.list(drive.root).any { it.isFolder && it.name == FOLDER })
    }

    @Test
    fun refusesTakenNamesWithoutChangingAnything() {
        val first = drive.rename(file("1.partial", "first").id, "a.jpg")
        drive.move(first.id, incoming, target)
        val second = drive.rename(file("2.partial", "second").id, "A.JPG")
        assertEquals(DriveError.NAME_TAKEN, errorOf { drive.move(second.id, incoming, target) })
        assertEquals(DriveError.NAME_TAKEN, errorOf { drive.createFile(incoming, "a.jpg") })
        assertEquals(DriveError.NAME_TAKEN, errorOf { drive.rename(file("3.partial").id, "a.jpg") })
        assertEquals("first", read(drive.find(target, "a.jpg")!!.id))
        assertEquals("second", read(drive.find(incoming, "a.jpg")!!.id))
        assertEquals(1, drive.list(target).size)
        assertEquals("a name the format does not allow", DriveError.NAME_TAKEN, errorOf { drive.createFolder(target, "a:b") })
    }

    @Test
    fun neverTouchesAnythingOutsideItsOwnFolder() {
        val placed = drive.move(file("a.jpg").id, incoming, target)
        assertThrows(DriveException::class.java) { drive.deleteFile(placed.id) }
        assertThrows(DriveException::class.java) { drive.deleteFile(target) }
        assertThrows(DriveException::class.java) { drive.deleteFile(incoming) }
        assertThrows(DriveException::class.java) { drive.rename(placed.id, "b.jpg") }
        assertThrows(DriveException::class.java) { drive.openWrite(placed.id) }
        assertEquals("a.jpg", read(placed.id))
        val file = file("b.jpg")
        drive.deleteFile(file.id)
        assertNull(drive.find(incoming, "b.jpg"))
    }

    @Test
    fun recognisesItsConnectionAndBackup() {
        drive.watchConnection()
        repeat(3) { assertTrue(drive.isPresent()) }
        val field = SafDrive::class.java.getDeclaredField("anchor").apply { isAccessible = true }
        assertNotNull("inodes are stable, so the connection is watched", field.get(drive))
        val other = SafDrive(Device.context.contentResolver, chosen.tree, chosen.root, backupId = "another")
        assertFalse(other.isPresent())
        assertEquals("stays gone", DriveError.GONE, errorOf { other.list(other.root) })
        assertEquals(DriveError.IO, errorOf { drive.list(DocId(chosen.root.value + "/missing")) })
    }

    /** A scan without new files goes on to copy, which asks again. */
    @Test
    fun watchingTwiceOpensOneFile() {
        val before = openFiles().size
        repeat(3) { drive.watchConnection() }
        assertEquals(before + 1, openFiles().size)
        assertTrue(drive.isPresent())
        drive.close()
        assertEquals(before, openFiles().size)
    }

    /** AC-46: what a drop-out and return looks like to an open file: the same path is now another file. */
    @Test
    fun noticesAnotherConnection() {
        drive.watchConnection()
        val output = drive.openWrite(drive.createFile(incoming, "open.partial").id)
        // Writes a new file with the same content and puts it in place of the old one.
        Device.shell("find $volume -path */.media-organiser/backup.txt -exec sed -i s/none/none/ {} +")
        val again = DriveChooser(Device.context).open(chosen)
        assertTrue("the backup itself is still valid", again.isPresent())
        Thread.sleep(1_100)
        assertEquals(DriveError.GONE, errorOf { drive.createFile(incoming, "late.partial") })
        assertFalse(drive.isPresent())
        assertEquals(DriveError.GONE, errorOf { output.stream.write(1) })
        output.close()
        assertNull(again.find(incoming, "late.partial"))
    }

    @Test
    fun measuresTheDrive() {
        val probe = file("probe.partial", "")
        val space = drive.space(probe.id)
        assertTrue("$space", space.freeBytes > 0 && space.blockBytes >= 512)
        Log.i(TAG, "space $space, refuses large files: ${drive.refusesLargeFiles(probe.id)}")
        assertEquals("the probe wrote nothing", 0L, drive.find(incoming, "probe.partial")!!.size)
    }

    @Test
    fun timings() {
        fun time(name: String, action: () -> Unit) {
            val start = System.nanoTime()
            repeat(ROUNDS) { action() }
            Log.i(TAG, "$name: ${(System.nanoTime() - start) / ROUNDS / 1000} us")
        }
        var n = 0
        val names = List(ROUNDS) { "$it.partial" }
        time("find missing") { drive.find(incoming, "missing") }
        time("find present") { drive.find(drive.root, FOLDER) }
        time("isPresent") { drive.isPresent() }
        val ids = ArrayList<DocId>()
        time("createFile") { ids += drive.createFile(incoming, names[n++]).id }
        n = 0
        time("write+sync") { drive.openWrite(ids[n++]).use { it.stream.write(1); it.sync() } }
        n = 0
        time("read") { read(ids[n++]) }
        n = 0
        time("rename") { ids[n] = drive.rename(ids[n], "$n.jpg").id; n++ }
        n = 0
        time("move") { drive.move(ids[n++], incoming, target) }
        val start = System.nanoTime()
        var files = 0
        val folders = ArrayDeque(listOf(drive.root))
        while (folders.isNotEmpty()) drive.list(folders.removeFirst()).forEach { if (it.isFolder) folders += it.id else files++ }
        Log.i(TAG, "listing the whole backup, $files files: ${(System.nanoTime() - start) / 1_000_000} ms")
    }

    private companion object {
        const val FOLDER = "SafDriveTest"
        const val TAG = "SafDriveTest"
        const val ROUNDS = 20
    }
}
