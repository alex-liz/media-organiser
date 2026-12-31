package io.github.alexliz.mediaorganiser.run

import io.github.alexliz.mediaorganiser.core.DocId
import io.github.alexliz.mediaorganiser.core.Drive
import io.github.alexliz.mediaorganiser.core.DriveError
import io.github.alexliz.mediaorganiser.core.DriveException
import io.github.alexliz.mediaorganiser.core.DriveOutput
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream

/** One connection to the drive, which can hold a file open to notice that the drive was away. */
interface ConnectedDrive : Drive, Closeable {
    fun watchConnection()
}

/**
 * Records how long the current storage call has been running, so that another thread can notice a stall, which the
 * blocked thread cannot. After [abandon] every call fails with GONE, so a thread that wakes up later changes nothing.
 */
class MonitoredDrive(private val drive: ConnectedDrive, private val clock: () -> Long) : ConnectedDrive {
    @Volatile
    private var abandoned = false

    @Volatile
    private var callStarted: Long? = null

    fun waitingMillis(): Long = callStarted?.let { clock() - it } ?: 0

    fun abandon() {
        abandoned = true
    }

    private inline fun <T> monitored(action: () -> T): T {
        if (abandoned) throw gone()
        val result = timed(action)
        if (abandoned) {
            // Opening a file succeeded after all. Nobody will use it, and an open file gets the app killed on eject.
            (result as? Closeable)?.close()
            throw gone()
        }
        return result
    }

    private inline fun <T> timed(action: () -> T): T {
        callStarted = clock()
        try {
            return action()
        } finally {
            callStarted = null
        }
    }

    private fun gone() = DriveException(DriveError.GONE, "The drive did not respond.")

    override val root get() = drive.root
    override val place get() = drive.place
    override fun watchConnection() = monitored { drive.watchConnection() }
    override fun isPresent() = !abandoned && timed { drive.isPresent() } && !abandoned
    override fun isStillPresent() = !abandoned && timed { drive.isStillPresent() } && !abandoned
    override fun list(folder: DocId) = monitored { drive.list(folder) }
    override fun find(folder: DocId, name: String) = monitored { drive.find(folder, name) }
    override fun createFolder(parent: DocId, name: String) = monitored { drive.createFolder(parent, name) }
    override fun createFile(parent: DocId, name: String) = monitored { drive.createFile(parent, name) }
    override fun rename(id: DocId, newName: String) = monitored { drive.rename(id, newName) }
    override fun move(id: DocId, from: DocId, to: DocId) = monitored { drive.move(id, from, to) }
    override fun deleteFile(id: DocId) = monitored { drive.deleteFile(id) }
    override fun space(fileOnDrive: DocId) = monitored { drive.space(fileOnDrive) }
    override fun refusesLargeFiles(probe: DocId) = monitored { drive.refusesLargeFiles(probe) }

    override fun openRead(id: DocId): InputStream {
        val input = monitored { drive.openRead(id) }
        return object : InputStream() {
            override fun read() = monitored { input.read() }
            override fun read(b: ByteArray, off: Int, len: Int) = monitored { input.read(b, off, len) }
            override fun close() = timed { input.close() }
        }
    }

    override fun openWrite(id: DocId): DriveOutput {
        val output = monitored { drive.openWrite(id) }
        return object : DriveOutput {
            override val stream = object : OutputStream() {
                override fun write(b: Int) = monitored { output.stream.write(b) }
                override fun write(b: ByteArray, off: Int, len: Int) = monitored { output.stream.write(b, off, len) }
            }

            override fun sync() = monitored { output.sync() }

            /** Allowed after [abandon]: it writes nothing. */
            override fun close() = timed { output.close() }
        }
    }

    override fun close() = timed { drive.close() }
}
