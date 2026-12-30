package io.github.alexliz.mediaorganiser.phone

import android.Manifest.permission.ACCESS_MEDIA_LOCATION
import android.Manifest.permission.READ_MEDIA_IMAGES
import android.Manifest.permission.READ_MEDIA_VIDEO
import android.Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
import org.junit.Assert.assertEquals
import org.junit.Test

class PhotoAccessTest {
    private fun of(vararg granted: String) = PhotoAccess.of { it in granted }

    @Test
    fun `AC-8 only all three permissions are full access`() {
        assertEquals(PhotoAccess.FULL, of(READ_MEDIA_IMAGES, READ_MEDIA_VIDEO, ACCESS_MEDIA_LOCATION))
        assertEquals(PhotoAccess.INCOMPLETE, of(READ_MEDIA_IMAGES, READ_MEDIA_VIDEO))
        assertEquals(PhotoAccess.INCOMPLETE, of(READ_MEDIA_IMAGES, ACCESS_MEDIA_LOCATION))
        assertEquals(PhotoAccess.INCOMPLETE, of(READ_MEDIA_VIDEO, ACCESS_MEDIA_LOCATION, READ_MEDIA_VISUAL_USER_SELECTED))
        assertEquals(PhotoAccess.SELECTED, of(READ_MEDIA_VISUAL_USER_SELECTED, ACCESS_MEDIA_LOCATION))
        assertEquals(PhotoAccess.NONE, of(ACCESS_MEDIA_LOCATION))
        assertEquals(PhotoAccess.NONE, of())
    }
}
