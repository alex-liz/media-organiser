package io.github.alexliz.mediaorganiser

import android.Manifest.permission.ACCESS_MEDIA_LOCATION
import android.Manifest.permission.READ_MEDIA_IMAGES
import android.Manifest.permission.READ_MEDIA_VIDEO
import android.content.pm.PackageManager.PERMISSION_GRANTED
import androidx.core.net.toUri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.alexliz.mediaorganiser.core.Cancellation
import io.github.alexliz.mediaorganiser.core.PhoneException
import io.github.alexliz.mediaorganiser.phone.MediaStorePhone
import io.github.alexliz.mediaorganiser.phone.PhotoAccess
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * AC-7. A permission cannot be withdrawn from a running test, so do it first, and run this class alone:
 * `adb shell pm revoke io.github.alexliz.mediaorganiser android.permission.ACCESS_MEDIA_LOCATION`
 */
@RunWith(AndroidJUnit4::class)
class WithoutLocationTest {
    @Test
    fun refusesToReadAlteredBytes() {
        val context = Device.context
        assumeTrue(context.checkSelfPermission(ACCESS_MEDIA_LOCATION) != PERMISSION_GRANTED)
        listOf(READ_MEDIA_IMAGES, READ_MEDIA_VIDEO).forEach {
            InstrumentationRegistry.getInstrumentation().uiAutomation.grantRuntimePermission(context.packageName, it)
        }
        assertEquals(PhotoAccess.INCOMPLETE, PhotoAccess.of(context))
        val photo = Device.jpeg("gps.jpg", location = true)
        val video = Device.mp4("gps.mp4")
        try {
            Device.place(photo, "/sdcard/DCIM/mo-location/gps.jpg")
            Device.place(video, "/sdcard/DCIM/mo-location/gps.mp4")
            val phone = MediaStorePhone(context, excludedVolume = null)
            val items = phone.list(Cancellation { false }) {}.items.filter { it.path.startsWith("DCIM/mo-location/") }
            assertEquals(2, items.size)
            items.forEach { item ->
                val original = if (item.isVideo) video else photo
                val plain = context.contentResolver.openInputStream(item.uri.toUri())!!.use { it.readBytes() }
                assertNotEquals("Android alters it silently", original.readBytes().toList(), plain.toList())
                assertThrows(PhoneException::class.java) { phone.open(item) }
            }
        } finally {
            Device.remove("/sdcard/DCIM/mo-location")
        }
    }
}
