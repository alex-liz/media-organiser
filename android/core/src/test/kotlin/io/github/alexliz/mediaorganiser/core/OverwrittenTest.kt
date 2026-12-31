package io.github.alexliz.mediaorganiser.core

import io.github.alexliz.mediaorganiser.core.fake.FakeDisk
import io.github.alexliz.mediaorganiser.core.fake.FakeDrive
import io.github.alexliz.mediaorganiser.core.fake.Fault
import io.github.alexliz.mediaorganiser.core.fake.ProcessStopped
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * "Replaced by another photo" is no problem and does not prevent a match, because someone did it on a computer. So a
 * photo that the drive has lost must never get there. Also: one backup on two drives.
 */
class OverwrittenTest {
    private val faults = listOf(Fault.StopProcess, Fault.StopProcessAfter, Fault.Disappear) +
        listOf(DriveError.IO, DriveError.FULL, DriveError.NAME_TAKEN).flatMap { listOf(Fault.Fail(it), Fault.FailAfter(it)) }

    private var checks = 0
    private var missing = 0
    private var runs = 0

    /** The drive loses photos, run files and lines of them. Nobody uses a computer. All photos have one of three names. */
    private fun history(seed: Int) {
        val random = Random(seed)
        val disk = FakeDisk()
        val phones = listOf("phone-1", "phone-2").map { World(disk, deviceId = it) }
        var number = 0
        fun <T> attempt(action: () -> T): T? = try {
            action()
        } catch (_: ProcessStopped) {
            null
        } catch (_: DriveException) {
            null
        } catch (_: BackupException) {
            null
        }
        repeat(25) {
            val world = phones.random(random)
            world.time = phones.maxOf { it.time } + if (random.nextInt(4) == 0) random.nextLong(-40, 5) * 86_400_000 else 60_000
            world.mode = if (random.nextInt(5) == 0) FolderMode.YEAR else FolderMode.YEAR_MONTH
            repeat(random.nextInt(3)) {
                val path = "DCIM/${random.nextInt(2)}/IMG_${random.nextInt(3)}.${if (random.nextBoolean()) "jpg" else "JPG"}"
                if (random.nextInt(3) == 0) world.phone.entries.values.randomOrNull(random)?.let { world.phone.remove(it.item.path) }
                else world.phone.put(path, "photo ${++number}".padEnd(random.nextInt(12, 15), '.').toByteArray())
            }
            if (random.nextInt(3) == 0) world.stored().keys.randomOrNull(random)?.let {
                if (random.nextInt(3) > 0) disk.delete("${World.BACKUP}/$it")
                else if (random.nextBoolean()) disk.loseContents("${World.BACKUP}/$it")
                else disk.put("${World.BACKUP}/$it", world.stored().getValue(it).let { bytes -> bytes.copyOf(random.nextInt(bytes.size + 1)) })
            }
            if (random.nextInt(5) == 0) world.runFiles().randomOrNull(random)?.let { run ->
                val lines = String(disk.files().getValue(run)).split('\n')
                when (random.nextInt(3)) {
                    0 -> disk.delete(run)
                    1 -> disk.put(run, lines.shuffled(random).drop(1).joinToString("\n").toByteArray())
                    else -> disk.put(run, disk.files().getValue(run).let { it.copyOf(random.nextInt(it.size + 1)) })
                }
            }
            fun connect(chance: Int) {
                val drive = world.connect()
                if (random.nextInt(chance) > 0) return
                val at = random.nextInt(1, 140)
                val fault = faults.random(random)
                drive.fault = { if (it.number == at) fault else null }
            }
            connect(2)
            attempt { world.backup() }?.let { runs++ }
            world.assertSafe()
            assertEquals("seed $seed", emptyList<StoredFile>(), world.index().superseded)
            connect(4)
            attempt { world.check() }?.let {
                checks++
                missing += it.missing.size
                assertEquals("seed $seed: lost by the drive, but called replaced by a person", emptyList<String>(), it.overwritten)
            }
        }
    }

    @Test
    fun `what the drive lost is never called replaced, whatever two phones and broken runs do afterwards`() {
        repeat(400) { history(it) }
        println("overwritten: $runs runs, $checks checks, $missing times missing")
        assertTrue("$runs $checks $missing", runs > 1000 && checks > 1000 && missing > 1000)
    }

    /**
     * A run file is missing for a while: a computer repairs the drive and brings it back, or someone who followed the
     * advice for an unreadable run file puts it back. Meanwhile another phone has used the name of the lost photo.
     */
    @Test
    fun `a photo that the drive lost is not called replaced if its run file comes back later`() {
        val first = World().apply {
            phone.put("DCIM/a.jpg", "stays")
            backup()
            phone.put("DCIM/IMG_0001.jpg", "lost by the drive")
            connect()
            assertTrue(backup().isComplete)
            assertTrue(apply { connect() }.check().allMatch)
            phone.remove("DCIM/IMG_0001.jpg") // allowed after that check
        }
        val copy = "${World.BACKUP}/2023/11/IMG_0001.jpg"
        val run = first.runFiles().last()
        val bytes = first.disk.files().getValue(run)
        first.disk.delete(run)
        first.disk.delete(copy)

        val second = World(first.disk, deviceId = "phone-2").apply { time = first.time + 60_000 }
        second.phone.put("DCIM/IMG_0001.jpg", "photo of the second phone")
        assertTrue(second.backup().isComplete)
        assertTrue("under the same name", copy in first.disk.files())
        first.disk.put(run, bytes)

        val report = first.apply { connect() }.check()
        assertFalse("a match for a photo that the drive lost, called replaced: ${report.overwritten}", report.allMatch)
    }

    /**
     * Someone copied the backup folder to a second drive, so both have the same ID. The remembered list is that of the
     * drive that was used last, and can be too short for the other one, so each drive needs its own.
     */
    @Test
    fun `a check of one drive does not match because the phone last used a copy of its backup folder`() {
        val a = World().apply {
            phone.put("DCIM/a.jpg", "a")
            assertTrue(backup().isComplete)
        }
        val b = FakeDisk().also { copy -> a.disk.files().forEach(copy::put) }
        a.phone.put("DCIM/only on A.jpg", "only on A")
        a.connect()
        assertTrue(a.backup().isComplete)
        assertTrue(a.apply { connect() }.check().allMatch)
        a.phone.remove("DCIM/only on A.jpg") // allowed after that check

        a.drive = FakeDrive(b, World.BACKUP)
        assertEquals("B has no notes of its own yet, and has lost nothing", ListStatus.UNKNOWN, a.backup().plan.listStatus)

        a.disk.delete(a.runFiles().last())
        a.disk.delete("${World.BACKUP}/2023/11/only on A.jpg")
        assertFalse("a match, but the photo is on neither drive", a.apply { connect() }.check().allMatch)
    }
}
