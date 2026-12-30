package io.github.alexliz.mediaorganiser.core

import io.github.alexliz.mediaorganiser.core.fake.Fault
import io.github.alexliz.mediaorganiser.core.fake.ProcessStopped
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Runs a small backup once for every storage call, with a different problem at that call each time. */
class InterruptionTest {
    private val existing = "Family/kept.jpg"

    /** By default the first photo needs more than one buffer. */
    private fun world(photoBytes: Int = 1_100_000) = World().apply {
        disk.put("${World.BACKUP}/$existing", "someone else's file".toByteArray())
        phone.put("DCIM/IMG_20240315.jpg", ByteArray(photoBytes) { (it * 31).toByte() })
        phone.put("DCIM/twin1.jpg", "twin")
        phone.put("DCIM/twin2.jpg", "twin")
        phone.put("Pictures/IMG_20240315.jpg", "same name, other content")
        phone.put("Pictures/undated.jpg", "undated".toByteArray(), modifiedSeconds = null)
    }

    /** Calls [test] for every call number that the run reaches, and returns how many there were. */
    private fun atEveryCall(fault: Fault, test: (World, BackupResult?) -> Unit): Int {
        var number = 1
        while (true) {
            var reached = false
            val world = world()
            val plan = world.plan()
            val drive = world.connect()
            drive.fault = { if (it.number == number) fault.also { reached = true } else null }
            val result = try {
                world.copy(plan)
            } catch (_: ProcessStopped) {
                null
            }
            if (!reached) return number - 1
            try {
                assertNothingIncomplete(world)
                world.assertSafe()
                if (result != null) assertEquals(0, world.drive.openFiles)
                test(world, result)
            } catch (e: Throwable) {
                throw AssertionError("$fault at ${drive.calls[number - 1]}: ${e.message}", e)
            }
            number++
        }
    }

    private fun assertNothingIncomplete(world: World) {
        val valid = world.phone.entries.values.map { sha256(it.bytes) }
        world.stored().filterKeys { it != existing }.forEach { (path, bytes) ->
            assertTrue("$path is incomplete", sha256(bytes) in valid)
        }
        assertEquals("someone else's file", String(world.stored().getValue(existing)))
    }

    private fun assertNextRunCompletes(world: World) {
        world.connect()
        assertTrue(world.backup().isComplete)
        world.disk.delete("${World.BACKUP}/$existing")
        world.assertAllStoredOnce()
        assertEquals(emptyList<String>(), world.incoming())
        world.assertSafe()
        world.phone.opened.clear()
        assertEquals(5, world.plan().alreadyBackedUp)
        assertEquals("records are complete", emptyList<String>(), world.phone.opened)
    }

    @Test
    fun `AC-19 the process stops before or after any call`() {
        listOf(Fault.StopProcess, Fault.StopProcessAfter).forEach { fault ->
            val calls = atEveryCall(fault) { world, result ->
                assertEquals(null, result)
                assertNextRunCompletes(world)
            }
            assertTrue("$calls", calls > 60)
        }
    }

    @Test
    fun `AC-19 any single call fails, with or without having taken effect`() {
        listOf(DriveError.IO, DriveError.FULL, DriveError.READ_ONLY, DriveError.NAME_TAKEN, DriveError.FILE_TOO_LARGE)
            .flatMap { listOf(Fault.Fail(it), Fault.FailAfter(it)) }
            .forEach { fault ->
                atEveryCall(fault) { world, result ->
                    val storedAll = world.stored().size == 5
                    if (result!!.isComplete) assertTrue("complete without all files", storedAll)
                    assertNextRunCompletes(world)
                }
            }
    }

    @Test
    fun `AC-43 and AC-44 the drive disappears at any call`() {
        atEveryCall(Fault.Disappear) { world, result ->
            assertEquals(StopReason.DRIVE_GONE, result!!.stopped)
            assertFalse(result.isComplete)
            val copied = world.stored().size - 1
            world.phone.opened.clear()
            world.connect()
            val plan = world.plan()
            assertEquals("only what is missing", 4 - copied, plan.jobs.size)
            assertNextRunCompletes(world)
        }
    }

    @Test
    fun `AC-46 the drive drops out and returns at any call`() {
        atEveryCall(Fault.DisappearAndReturn) { world, result ->
            // Only a drop before the index file was opened, or while it was closed, can go unnoticed. SafDrive notices
            // sooner than this fake: see its own check of the connection.
            val reasons = setOf(StopReason.DRIVE_GONE, StopReason.INDEX_NOT_SAVED)
            if (result!!.isComplete) assertEquals(5, world.stored().size) else assertTrue(result.stopped in reasons)
            assertNextRunCompletes(world)
        }
    }

    @Test
    fun `AC-44 the last index file is cut short anywhere or ends in garbage`() {
        val reference = world(photoBytes = 100).apply { backup() }
        val run = reference.runFiles().single()
        val length = reference.disk.files().getValue(run).size
        for (cut in 0 until length step 13) {
            listOf(ByteArray(0), byteArrayOf(0, 0, 0, -1, 10, 9)).forEach { tail ->
                val world = world(photoBytes = 100).apply { backup() }
                val file = world.runFiles().single()
                world.disk.put(file, world.disk.files().getValue(file).copyOf(cut) + tail)
                world.connect()
                assertEquals("cut at $cut", 0, world.plan().jobs.size)
                assertNextRunCompletes(world)
            }
        }
    }

    @Test
    fun `AC-45 recent files lost their contents in a disconnect`() {
        atEveryCall(Fault.Disappear) { world, _ ->
            val lost = world.stored().keys.filter { it != existing }
            lost.forEach { world.disk.loseContents("${World.BACKUP}/$it") }
            val index = world.index()
            // Once the end record is on the drive, the run counts as closed.
            val recorded = if (index.suspect.isEmpty()) emptySet() else index.files.keys
            world.connect()
            val plan = world.plan()
            assertEquals(recorded, plan.damaged.toSet())
            if (index.files.isNotEmpty() && index.suspect.isEmpty()) return@atEveryCall
            assertEquals(4, plan.jobs.size)
            assertTrue(world.copy(plan).isComplete)
            assertTrue("damaged files are left alone", world.stored().keys.containsAll(lost))
            val good = world.stored().values.map(::sha256).toSet()
            assertTrue(world.phone.entries.values.all { sha256(it.bytes) in good })
            world.assertSafe()
        }
    }
}
