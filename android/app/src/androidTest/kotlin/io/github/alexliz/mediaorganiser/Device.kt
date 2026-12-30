package io.github.alexliz.mediaorganiser

import android.app.Instrumentation
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaScannerConnection
import android.os.ParcelFileDescriptor
import androidx.exifinterface.media.ExifInterface
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Helpers for tests on a device. Media is generated, and placed by the shell so that this app does not own it. */
object Device {
    private val instrumentation: Instrumentation get() = InstrumentationRegistry.getInstrumentation()
    val context: Context get() = instrumentation.targetContext

    fun shell(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))
            .use { it.readBytes().toString(Charsets.UTF_8) }.trim()

    fun allowFullAccess() = io.github.alexliz.mediaorganiser.phone.PhotoAccess.permissions.forEach {
        instrumentation.uiAutomation.grantRuntimePermission(context.packageName, it)
    }

    fun sha256(path: String): String = shell("sha256sum $path").substringBefore(' ')

    /** Puts a file on shared storage as another app would, and waits until MediaStore knows it. */
    fun place(source: File, target: String) {
        shell("mkdir -p ${target.substringBeforeLast('/')}")
        shell("cp ${source.path} $target")
        scan(target)
    }

    fun remove(folder: String) {
        val files = shell("find $folder -type f").lines().filter { it.isNotEmpty() }
        shell("rm -r $folder")
        files.forEach(::scan)
    }

    private fun scan(path: String) {
        val done = CountDownLatch(1)
        MediaScannerConnection.scanFile(context, arrayOf(path), null) { _, _ -> done.countDown() }
        check(done.await(20, TimeUnit.SECONDS)) { "not scanned: $path" }
    }

    private fun temporary(name: String) = File(context.externalCacheDir, name).apply { delete() }

    fun jpeg(name: String, colour: Int = Color.RED, location: Boolean = false): File = temporary(name).also { file ->
        val bitmap = Bitmap.createBitmap(64, 48, Bitmap.Config.ARGB_8888).apply { eraseColor(colour) }
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        ExifInterface(file).apply {
            setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, "2019:02:03 04:05:06")
            if (location) setLatLong(48.2082, 16.3738)
            saveAttributes()
        }
    }

    /** A video track with one made-up frame: enough for MediaStore and for a location box. */
    fun mp4(name: String): File = temporary(name).also { file ->
        val muxer = MediaMuxer(file.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        muxer.setLocation(48.2082f, 16.3738f)
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, 64, 48).apply {
            setByteBuffer("csd-0", ByteBuffer.wrap(byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0, 0x0a, 0x11, 0x22, 0x33)))
            setByteBuffer("csd-1", ByteBuffer.wrap(byteArrayOf(0, 0, 0, 1, 0x68, 0x11, 0x22)))
        }
        val track = muxer.addTrack(format)
        muxer.start()
        val frame = byteArrayOf(0, 0, 0, 1, 0x65, 1, 2, 3, 4, 5, 6, 7)
        repeat(2) { n ->
            val info = MediaCodec.BufferInfo().apply { set(0, frame.size, n * 40_000L, MediaCodec.BUFFER_FLAG_KEY_FRAME) }
            muxer.writeSampleData(track, ByteBuffer.wrap(frame), info)
        }
        muxer.stop()
        muxer.release()
    }
}
