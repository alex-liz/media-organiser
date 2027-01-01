package io.github.alexliz.mediaorganiser.core

import io.github.alexliz.mediaorganiser.core.fake.Fault
import io.github.alexliz.mediaorganiser.core.fake.ProcessStopped
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Ignore
import org.junit.Test
import kotlin.random.Random

/**
 * People delete photos that the app has shown as copied. So if the drive loses such a copy and the photo has left the
 * phone, no check may match before the app has said that something is wrong. Whatever happened in between.
 */
class ShownCopiesTest {
    private var matches = 0
    private var losses = 0
    private var shownCopies = 0
    private var interrupted = 0

    private fun history(seed: Int) {
        val random = Random(seed)
        val world = World()
        var number = 0

        /** SHA-256 of everything shown, and of what was lost since the app last said that something is wrong. */
        val shown = HashSet<String>()
        val untold = HashSet<String>()
        val log = ArrayList<String>()
        fun onDrive() = world.stored().values.mapTo(HashSet(), ::sha256)
        fun onPhone() = world.phone.entries.values.mapTo(HashSet()) { sha256(it.bytes) }

        /** After that, nobody relies on copies that the backup's list does not know, whether they are still there or not. */
        fun told() {
            untold.clear()
            shown.retainAll(world.index().contents)
        }
        fun <T> attempt(action: () -> T): T? = try {
            action()
        } catch (_: ProcessStopped) {
            null
        } catch (_: DriveException) {
            null
        } catch (_: BackupException) {
            null
        }

        fun connect(chance: Int) {
            world.connect()
            if (random.nextInt(chance) > 0) return
            val at = random.nextInt(1, 150)
            val fault = listOf(Fault.StopProcess, Fault.StopProcessAfter, Fault.Disappear, Fault.Disappear, Fault.Fail(DriveError.IO)).random(random)
            world.drive.fault = { if (it.number == at) fault else null }
        }

        fun backup() {
            val plan = attempt(world::plan) ?: return log.plusAssign("scan failed")
            log += "scan: ${plan.listStatus}, jobs ${plan.jobs.map { it.source.path }}"
            if (plan.listStatus != ListStatus.CONFIRMED) told()
            when (random.nextInt(8)) {
                0 -> return // left at the summary
                1 -> world.phone.entries.values.randomOrNull(random)?.let { world.phone.remove(it.item.path) }
                2 -> world.phone.entries.values.randomOrNull(random)?.let { world.phone.put(it.item.path, "edited ${++number}") }
            }
            val step = if (random.nextInt(4) == 0) random.nextInt(1, 12) else 0
            var steps = 0
            world.memory.onStep = { if (++steps == step) throw ProcessStopped() }
            var left = random.nextInt(1, 6)
            world.phone.onRead = { if (random.nextInt(6) == 0 && --left == 0) world.cancelled = true }
            val copier = world.copier()
            val before = onPhone() + plan.jobs.mapNotNull { it.sha256 }
            val result = attempt { copier.run(plan, world.cancel, world.progress).remember(world.memory) }
            world.memory.onStep = {}
            world.phone.onRead = {}
            world.cancelled = false
            if (result == null) interrupted++
            val copied = copier.snapshot(plan, null).items.filter { it.outcome == Outcome.COPIED }
            // What the drive holds at the shown path right now is what was shown.
            copied.mapNotNull { world.stored()[it.drivePath] }.map(::sha256).filter { it in before }.let { shown += it; shownCopies += it.size }
            log += "  copied ${copied.map { it.drivePath }}, ${result?.stopped ?: if (result == null) "KILLED" else "end"}"
        }
        repeat(30) {
            world.time += 60_000
            repeat(random.nextInt(4)) {
                val path = "DCIM/IMG_${random.nextInt(6)}.jpg"
                when (random.nextInt(5)) {
                    0 -> world.phone.entries.remove("external_primary:$path")
                    1 -> world.phone.entries.values.randomOrNull(random)?.let { world.phone.put("DCIM/copy ${random.nextInt(2)}.jpg", it.bytes) }
                    else -> world.phone.put(path, "photo ${++number}".padEnd(random.nextInt(12, 14), '.').toByteArray())
                }
            }
            world.memory.full = random.nextInt(12) == 0
            world.memory.refusesCopies = random.nextInt(15) == 0
            connect(2)
            backup()
            world.assertSafe()

            if (random.nextInt(3) == 0) {
                val before = onDrive()
                // The newest things go first, often a whole run with its record.
                world.runFiles().takeLast(random.nextInt(1, 3)).forEach { run ->
                    val paths = BackupIndex.parse(listOf(String(world.disk.files().getValue(run)).split('\n').filter(String::isNotEmpty))).files.keys
                    if (random.nextInt(4) > 0) paths.filter { it in world.stored() }.forEach {
                        if (random.nextInt(4) > 0) world.disk.delete("${World.BACKUP}/$it") else world.disk.loseContents("${World.BACKUP}/$it")
                    }
                    if (random.nextInt(4) > 0) world.disk.delete(run)
                }
                if (random.nextInt(3) == 0) world.stored().keys.randomOrNull(random)?.let { world.disk.delete("${World.BACKUP}/$it") }
                val gone = (before - onDrive()).filter { it in shown }
                losses += gone.size
                untold += gone
                log += "drive lost ${before.size - onDrive().size}, run files left ${world.runFiles().size}"
                if (random.nextInt(2) == 0) world.phone.entries.keys.removeAll { random.nextBoolean() }
            }
            if (random.nextInt(3) > 0) return@repeat
            connect(5)
            val report = attempt { world.check() } ?: return@repeat
            log += "check: match ${report.allMatch}, ${report.list}, missing ${report.missing}"
            if (!report.allMatch) {
                if (report.stopped == null || report.hasProblems) told()
                return@repeat
            }
            matches++
            val bad = untold - onDrive() - onPhone()
            assertTrue("seed $seed: match, but shown, lost and never told: $bad\n${log.joinToString("\n")}", bad.isEmpty())
        }
    }

    @Test
    fun `no check matches while a copy that was shown is lost and nobody was told`() {
        repeat(500) { history(it) }
        println("shown: $shownCopies copies, $losses lost, $interrupted runs killed, $matches matches")
        assertTrue("$shownCopies $losses $interrupted $matches", losses > 1000 && interrupted > 1000 && matches > 500)
    }

    /**
     * The phone was full, so a copy could not be noted and was not reported. The next scan finds the file and counts it
     * as already backed up. That is a statement people rely on as well, but it is not noted anywhere before the run ends.
     */
    @Ignore("Fails: known defect S in docs/TEST_REPORT.md. Remove this line when it is fixed.")
    @Test
    fun `a photo that a scan called already backed up is not forgotten if the drive then loses it`() {
        val world = World().apply {
            phone.put("DCIM/a.jpg", "a")
            assertTrue(backup().isComplete)
            phone.put("DCIM/late.jpg", "late")
            connect()
            memory.refusesCopies = true
            assertEquals(StopReason.COPY_NOT_NOTED, backup().stopped)
            memory.refusesCopies = false
            phone.put("DCIM/later.jpg", "later")
            connect()
        }
        val plan = world.plan()
        assertEquals("late.jpg counts as backed up", 2 to 1, plan.alreadyBackedUp to plan.newItems)
        world.drive.fault = { if (it.name == "write" && it.path.endsWith("1.partial")) Fault.Disappear else null }
        assertEquals(StopReason.DRIVE_GONE, world.copy(plan).stopped)

        world.runFiles().drop(1).forEach(world.disk::delete)
        world.disk.delete("${World.BACKUP}/2023/11/late.jpg")
        world.phone.remove("DCIM/late.jpg")
        assertTrue(world.apply { connect() }.backup().isComplete)
        assertFalse("a match, but late.jpg is nowhere and nobody was told", world.apply { connect() }.check().allMatch)
    }
}
