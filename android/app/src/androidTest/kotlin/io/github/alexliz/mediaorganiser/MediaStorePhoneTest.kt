package io.github.alexliz.mediaorganiser

import android.provider.MediaStore
import android.util.Log
import androidx.exifinterface.media.ExifInterface
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.alexliz.mediaorganiser.core.Cancellation
import io.github.alexliz.mediaorganiser.core.PhoneException
import io.github.alexliz.mediaorganiser.core.PhoneItem
import io.github.alexliz.mediaorganiser.phone.MediaStorePhone
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.security.MessageDigest

@RunWith(AndroidJUnit4::class)
class MediaStorePhoneTest {
    private val phone = MediaStorePhone(Device.context, excludedVolume = null)
    private val folders = listOf(
        "DCIM/mo-test", "Download/mo-test", "Pictures/mo-test", "Movies/mo-test", "Android/media/com.example.motest/Sent",
    )

    @Before
    fun setUp() = Device.allowFullAccess()

    @After
    fun tearDown() = folders.forEach { Device.remove("/sdcard/$it") }

    private fun list() = phone.list(Cancellation { false }) {}
    private fun find(path: String): PhoneItem = list().items.single { it.path == path }

    private fun read(item: PhoneItem): ByteArray = phone.open(item).use { file ->
        file.input.readBytes().also { assertEquals(it.size.toLong(), file.stamp().size) }
    }

    private fun sha256(bytes: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /** AC-6 */
    @Test
    fun originalBytesIncludingLocation() {
        val photo = "/sdcard/DCIM/mo-test/gps.jpg"
        val video = "/sdcard/Movies/mo-test/gps.mp4"
        Device.place(Device.jpeg("gps.jpg", location = true), photo)
        Device.place(Device.mp4("gps.mp4"), video)
        listOf(photo to "DCIM/mo-test/gps.jpg", video to "Movies/mo-test/gps.mp4").forEach { (file, path) ->
            assertEquals(path, Device.sha256(file), sha256(read(find(path))))
        }
        val inPhoto = ExifInterface(read(find("DCIM/mo-test/gps.jpg")).inputStream()).latLong
        assertEquals(48.2082, inPhoto!![0], 0.001)
        assertTrue("location box", "+48.2082" in String(read(find("Movies/mo-test/gps.mp4")), Charsets.ISO_8859_1))
        assertEquals("2019:02:03 04:05:06", phone.readExif(find("DCIM/mo-test/gps.jpg")).original)
        assertEquals(true, find("Movies/mo-test/gps.mp4").isVideo)
    }

    /** AC-9 */
    @Test
    fun findsMediaInAllSharedFolders() {
        folders.forEachIndexed { i, folder -> Device.place(Device.jpeg("$i.jpg", colour = i * 1000), "/sdcard/$folder/$i.jpg") }
        val listing = list()
        folders.forEachIndexed { i, folder ->
            val item = listing.items.single { it.path == "$folder/$i.jpg" }
            assertEquals(MediaStore.VOLUME_EXTERNAL_PRIMARY, item.volume)
            assertTrue(item.size > 0 && item.modifiedSeconds != null && item.generation > 0)
        }
        assertEquals(emptyList<Any>(), listing.issues)
        assertEquals(0, listing.binned)
        assertEquals(0, listing.pending)
    }

    /** The size and whole seconds that the file system gives, seen by the shell. */
    private fun stat(file: String) = Device.shell("stat -c %s:%Y $file")
    private fun MediaStorePhone.statOf(item: PhoneItem) = stamp(item).let { "${it.size}:${it.modifiedMillis / 1000}" }

    @Suppress("UNCHECKED_CAST")
    private fun pathsOf(phone: MediaStorePhone) =
        MediaStorePhone::class.java.getDeclaredField("paths").apply { isAccessible = true }.get(phone) as MutableMap<String, String>

    /** D18: the path that MediaStore gives can be examined in every folder, and the fallback gives the same answer. */
    @Test
    fun examinesFilesByPathAndByOpeningThem() {
        folders.forEachIndexed { i, folder -> Device.place(Device.jpeg("$i.jpg", colour = i * 1000), "/sdcard/$folder/$i.jpg") }
        folders.forEachIndexed { i, folder ->
            val item = find("$folder/$i.jpg")
            val expected = stat("/sdcard/$folder/$i.jpg")
            assertEquals(expected, phone.statOf(item))
            // Nothing can be opened under this URI, so only the path can have given the answer.
            val nowhere = item.copy(uri = "content://media/external_primary/images/media/999999999")
            pathsOf(phone)[nowhere.uri] = pathsOf(phone).getValue(item.uri)
            assertEquals(folder, expected, phone.statOf(nowhere))
            // Without a path, or with one that is out of date, the file is opened.
            val fresh = MediaStorePhone(Device.context, excludedVolume = null)
            assertEquals(folder, expected, fresh.statOf(item))
            pathsOf(fresh)[item.uri] = "/storage/emulated/0/no/such/file.jpg"
            assertEquals(folder, expected, fresh.statOf(item))
        }
    }

    /** AC-62: an app writes to the file by its path and does not tell MediaStore. */
    @Test
    fun noticesAnEditThatMediaStoreMissed() {
        val file = "/sdcard/Pictures/mo-test/edited.jpg"
        Device.place(Device.jpeg("edited.jpg"), file)
        val before = find("Pictures/mo-test/edited.jpg")
        assertEquals("${before.size}:${before.modifiedSeconds}", phone.statOf(before))
        Thread.sleep(1_100)
        Device.shell("dd if=/dev/zero of=$file bs=1 seek=${before.size} count=7 conv=notrunc")
        assertEquals("the edit itself", "${before.size + 7}", Device.shell("stat -c %s $file"))
        val after = find("Pictures/mo-test/edited.jpg")
        assumeTrue("MediaStore noticed, so this shows nothing", after == before)
        assertEquals(before.size + 7, phone.stamp(after).size)
        assertTrue(phone.stamp(after).modifiedMillis / 1000 > before.modifiedSeconds!!)
        assertEquals(stat(file), phone.statOf(after))
    }

    @Test
    fun cannotExamineAFileThatIsGone() {
        Device.place(Device.jpeg("gone.jpg"), "/sdcard/DCIM/mo-test/gone.jpg")
        val item = find("DCIM/mo-test/gone.jpg")
        Device.remove("/sdcard/DCIM/mo-test")
        assertThrows(PhoneException::class.java) { phone.stamp(item) }
    }

    /** Not a test of speed, only a record of it. */
    @Test
    fun timings() {
        val start = System.nanoTime()
        val items = list().items
        val listed = System.nanoTime()
        items.forEach(phone::stamp)
        val stamped = System.nanoTime()
        val some = items.take(200)
        val fresh = MediaStorePhone(Device.context, excludedVolume = null)
        some.forEach(fresh::stamp)
        val opened = System.nanoTime()
        Log.i(
            "MediaStorePhoneTest",
            "${items.size} items: listed in ${(listed - start) / 1_000_000} ms, examined in ${(stamped - listed) / 1_000_000} ms; " +
                "${some.size} by opening in ${(opened - stamped) / 1_000_000} ms",
        )
    }

    /** AC-10, AC-11: an excluded volume is not a source, and a missing one is an issue. */
    @Test
    fun leavesOutTheDestinationAndReportsAMissingVolume() {
        Device.place(Device.jpeg("a.jpg"), "/sdcard/DCIM/mo-test/a.jpg")
        val without = MediaStorePhone(Device.context, "EXTERNAL_PRIMARY").list(Cancellation { false }) {}
        assertTrue(without.items.none { it.volume == MediaStore.VOLUME_EXTERNAL_PRIMARY })
        assertEquals(1, without.issues.size)
    }
}
