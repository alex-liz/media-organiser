package io.github.alexliz.mediaorganiser.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the next scan does with the findings of Check backup, and with a drive that changed after the scan. */
class AfterCheckTest {
    private val world = World().apply {
        repeat(3) { phone.put("DCIM/$it.jpg", "content $it") }
        assertTrue(backup().isComplete)
        connect()
    }

    private fun path(n: Int) = "${World.BACKUP}/2023/11/$n.jpg"
    private fun check() = BackupChecker(world.connect(), world.findings, world.memory).check({ false }) { _, _ -> }
    private fun goodCopies(): Set<String> = world.stored().values.map(::sha256).toSet()

    @Test
    fun `a copy that a check proved damaged is not counted as a backup by the next scan`() {
        world.disk.loseContents(path(1))
        assertEquals(listOf("2023/11/1.jpg"), check().damaged)

        world.connect()
        val result = world.backup()
        val allSafe = world.phone.entries.values.all { sha256(it.bytes) in goodCopies() }
        assertFalse("reported complete although 1.jpg has no intact copy", result.isComplete && !allSafe)
        assertTrue("1.jpg is copied again", allSafe)
    }

    @Test
    fun `a copy that a check found missing is copied again and the next check is clean`() {
        world.disk.delete(path(1))
        assertEquals(listOf("2023/11/1.jpg"), check().missing)
        world.connect()
        assertTrue(world.backup().isComplete)
        world.assertAllStoredOnce()
        assertTrue(check().allMatch)
    }

    @Test
    fun `after a moved copy was recognised by a scan, a check no longer reports it as missing`() {
        world.disk.moveOnComputer(path(1), "${World.BACKUP}/Holiday/best.jpg")
        world.connect()
        assertTrue(world.backup().isComplete)
        world.assertAllStoredOnce()
        assertEquals(emptyList<String>(), check().missing)
    }

    @Test
    fun `a copy that a scan reported as damaged does not pass a later check`() {
        val run = world.runFiles().single()
        val lines = String(world.disk.files().getValue(run)).lines().dropLast(2) // the run was not closed
        world.disk.put(run, lines.joinToString("\n", postfix = "\n").toByteArray())
        world.disk.loseContents(path(1))
        world.phone.remove("DCIM/1.jpg") // so it is not copied again: this was the only copy
        world.connect()
        assertEquals(listOf("2023/11/1.jpg"), world.backup().plan.damaged)
        assertFalse("\"All files match\" although one is known to be damaged", check().allMatch)
    }

    @Test
    fun `backup files deleted between the scan and Start backup do not end in a complete result`() {
        world.phone.put("DCIM/new.jpg", "new photo")
        val plan = world.plan()
        world.disk.delete(path(1)) // unplugged, changed on a computer and connected again while the summary was open
        world.connect()
        val result = world.copy(plan)
        val allSafe = world.phone.entries.values.all { sha256(it.bytes) in goodCopies() }
        assertFalse("reported complete although 1.jpg is no longer on the drive", result.isComplete && !allSafe)
    }
}
