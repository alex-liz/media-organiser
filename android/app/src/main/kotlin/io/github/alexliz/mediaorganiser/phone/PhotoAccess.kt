package io.github.alexliz.mediaorganiser.phone

import android.Manifest.permission.ACCESS_MEDIA_LOCATION
import android.Manifest.permission.READ_MEDIA_IMAGES
import android.Manifest.permission.READ_MEDIA_VIDEO
import android.Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
import android.content.Context
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.os.Build

/** What the user currently allows. Never store it: it can change at any time. */
enum class PhotoAccess {
    /** All photos and videos, with their location data. The only level at which a backup can be complete. */
    FULL,

    /** Only the photos and videos that the user selected. */
    SELECTED,

    /** Some of the permissions, but not all. */
    INCOMPLETE,
    NONE;

    companion object {
        /** Requested together, so that Android can offer the choice of all or selected photos. */
        val permissions: Array<String> = buildList {
            add(READ_MEDIA_IMAGES)
            add(READ_MEDIA_VIDEO)
            add(ACCESS_MEDIA_LOCATION)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) add(READ_MEDIA_VISUAL_USER_SELECTED)
        }.toTypedArray()

        fun of(context: Context): PhotoAccess =
            of { context.checkSelfPermission(it) == PERMISSION_GRANTED }

        fun of(isGranted: (String) -> Boolean): PhotoAccess {
            val images = isGranted(READ_MEDIA_IMAGES)
            val video = isGranted(READ_MEDIA_VIDEO)
            return when {
                images && video && isGranted(ACCESS_MEDIA_LOCATION) -> FULL
                images || video -> INCOMPLETE
                isGranted(READ_MEDIA_VISUAL_USER_SELECTED) -> SELECTED
                else -> NONE
            }
        }
    }
}
