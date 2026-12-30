package io.github.alexliz.mediaorganiser.core

import io.github.alexliz.mediaorganiser.core.fake.Fault
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/** Reasons for stopping that the design leaves open or that the builder chose. */
class StopReasonTest {
    private val world = World().apply { repeat(5) { phone.put("DCIM/$it.jpg", "x".repeat(it + 1)) } }

    @Test
    fun `AC-21 and AC-48 failed read-backs and drive errors are counted together`() {
        val plan = world.plan()
        world.connect()
        world.drive.corruptReadBack = { it.endsWith("/1.partial") || it.endsWith("/3.partial") }
        world.drive.fault = { if (it.name == "write" && it.path.endsWith("/2.partial")) Fault.Fail(DriveError.IO) else null }
        val result = world.copy(plan)
        assertEquals(StopReason.DRIVE_FAULTY, result.stopped)
        assertEquals(3, result.items.count { it.outcome == Outcome.FAILED })
        assertEquals(2, result.notBackedUp - 3)
    }

    @Test
    fun `two drive faults do not stop the run`() {
        val plan = world.plan()
        world.connect().corruptReadBack = { it.endsWith("/1.partial") || it.endsWith("/3.partial") }
        val result = world.copy(plan)
        assertNull(result.stopped)
        assertFalse(result.isComplete)
        assertEquals(3, result.copied)
    }

    @Test
    fun `an index write that fails because the drive is full or read-only says so`() {
        mapOf(DriveError.FULL to StopReason.DRIVE_FULL, DriveError.READ_ONLY to StopReason.DRIVE_READ_ONLY).forEach { (error, reason) ->
            val plan = world.plan()
            world.connect().fault = { if (it.name == "write" && it.path.endsWith(".tsv")) Fault.Fail(error) else null }
            val result = world.copy(plan)
            assertEquals(reason, result.stopped)
            assertFalse(result.isComplete)
        }
    }
}
