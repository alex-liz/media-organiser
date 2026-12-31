package io.github.alexliz.mediaorganiser.core

import io.github.alexliz.mediaorganiser.core.fake.FakeDisk
import io.github.alexliz.mediaorganiser.core.fake.Fault
import io.github.alexliz.mediaorganiser.core.fake.ProcessStopped
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * Random histories of two phones that share a drive and have different clocks. Unlike in [RandomHistoryTest], things
 * also change between the scan and Start: the other phone makes a backup, files on the drive are deleted, moved, cut
 * short or damaged, and photos are edited, some of them without MediaStore's knowledge.
 */
class TwoPhonesHistoryTest {
    private val faults = listOf(Fault.StopProcess, Fault.StopProcessAfter, Fault.Disappear, Fault.DisappearAndReturn) +
        listOf(DriveError.IO, DriveError.FULL, DriveError.READ_ONLY).flatMap { listOf(Fault.Fail(it), Fault.FailAfter(it)) }

    private var completeRuns = 0
    private var changedRuns = 0
    private var otherRuns = 0
    private var excused = 0
    private var matches = 0
    private var incompleteLists = 0

    private inner class History(seed: Int) {
        val random = Random(seed)
        val disk = FakeDisk()
        val phones = listOf(World(disk, deviceId = "phone-1"), World(disk, deviceId = "phone-2").apply { time += random.nextLong(-90, 90) * 86_400_000 })
        val everOnAPhone = HashSet<String>()
        val damagedContent = HashSet<String>()

        /** Damaged files, with the phones that read them to the end on a connection without faults. */
        val damagedPaths = HashMap<String, MutableSet<World>>()
        /** The photos that the last complete result on each phone covered. */
        val covered = HashMap<World, Collection<String>>()
        var number = 0
        var faultHappened = false

        fun content() = "photo ${random.nextInt(40)}".padEnd(random.nextInt(9, 12), '.').toByteArray()
        fun onDrive(path: String) = "${World.BACKUP}/$path"
        fun chance(n: Int) = random.nextInt(n) == 0

        fun changePhone(world: World) {
            val path = "DCIM/${random.nextInt(4)}/IMG_${random.nextInt(6)}.jpg"
            val present = world.phone.entries.values.toList()
            when (random.nextInt(5)) {
                0, 1 -> world.phone.put(path, content()).also { world.phone.stamps.remove(path) }
                2 -> present.randomOrNull(random)?.item?.path?.let {
                    if (present.none { e -> e.item.path == path }) {
                        world.phone.stamps.remove(it)
                        world.phone.rename(it, path)
                    }
                }
                3 -> present.randomOrNull(random)?.let {
                    world.phone.stamps.remove(it.item.path)
                    world.phone.remove(it.item.path)
                }
                // Edited by path: only the file itself knows its new size and time.
                else -> present.randomOrNull(random)?.let {
                    it.bytes = content()
                    world.phone.stamps[it.item.path] = Stamp(it.bytes.size.toLong(), 1_700_000_000_000 + ++number * 1000L)
                }
            }
            everOnAPhone += world.phone.entries.values.map { sha256(it.bytes) }
        }

        fun changeDrive(world: World) {
            val path = world.stored().keys.randomOrNull(random) ?: return
            val bytes = world.stored().getValue(path)
            when (random.nextInt(5)) {
                0 -> disk.delete(onDrive(path)).also { damagedPaths -= path }
                1 -> disk.moveOnComputer(onDrive(path), onDrive("Sorted/${++number}.jpg")).also { damagedPaths -= path }
                2 -> disk.put(onDrive(path), bytes.copyOf(random.nextInt(bytes.size.coerceAtLeast(1)))).also {
                    damagedContent += sha256(world.stored().getValue(path))
                    damagedPaths -= path
                }
                3 -> {
                    if (sha256(bytes) !in damagedContent) damagedPaths[path] = HashSet()
                    disk.loseContents(onDrive(path))
                    damagedContent += sha256(world.stored().getValue(path))
                }
                else -> world.runFiles().randomOrNull(random)?.let {
                    if (chance(3)) return disk.delete(it)
                    val lines = disk.files().getValue(it)
                    disk.put(it, lines.copyOf(random.nextInt(lines.size + 1)))
                }
            }
        }

        fun connect(world: World) {
            val drive = world.connect()
            drive.noticesReturn = true
            faultHappened = false
            if (!chance(3)) return
            val at = random.nextInt(1, 140)
            val fault = faults.random(random)
            drive.fault = { if (it.number == at) fault.also { faultHappened = true } else null }
        }

        fun <T> attempt(world: World, action: () -> T): T? {
            val before = world.stored().mapValues { sha256(it.value) }
            val result = try {
                action()
            } catch (_: ProcessStopped) {
                null
            } catch (_: DriveException) {
                null
            } catch (_: BackupException) {
                null
            }
            val after = world.stored().mapValues { sha256(it.value) }
            before.forEach { (path, sha) -> assertEquals("$path was changed", sha, after[path]) }
            assertTrue("something incomplete was stored", (everOnAPhone + damagedContent).containsAll(after.values))
            world.assertSafe()
            if (!faultHappened) damagedPaths.forEach { (path, readBy) -> if (onDrive(path) in world.drive.readToEnd) readBy += world }
            return result
        }

        fun run(world: World, between: () -> Unit) {
            connect(world)
            // What the drive tells this phone when it scans.
            val atScan = world.index()
            // The scan has to read these.
            val suspectAndDamaged = atScan.suspect.filter { it in damagedPaths }.toSet()
            val plan = attempt(world) { world.plan() } ?: return
            val listed = plan.listing.items.associate { it.path to sha256(world.phone.entries.getValue(it.uri).bytes) }
            if (plan.jobs.isNotEmpty()) {
                between()
                connect(world)
            }
            val result = attempt(world) { world.copy(plan) } ?: return
            if (!result.isComplete) {
                if (result.stopped == StopReason.BACKUP_CHANGED) changedRuns++ else otherRuns++
                return
            }
            completeRuns++
            val stored = world.stored().mapValues { sha256(it.value) }
            val now = world.phone.entries.values.associate { it.item.path to sha256(it.bytes) }
            // A photo that was edited or deleted meanwhile was not promised.
            covered[world] = listed.filter { (path, sha) -> now[path] == sha }.values
            val missing = listed.filter { (path, sha) -> now[path] == sha && sha !in stored.values }
            if (missing.isEmpty()) return
            val records = atScan.files.values + world.index().files.values
            val hidden = damagedPaths.filterValues { world !in it }.keys
                .flatMap { path -> records.filter { it.path == path && it.finding !in atScan.findings } }
                .filter { stored[it.path] in damagedContent && it.path !in suspectAndDamaged }.map { it.sha256 }
            assertEquals("complete, but not on the drive", emptyMap<String, String>(), missing.filterValues { it !in hidden })
            excused++
        }

        fun play() = repeat(20) {
            val (world, other) = phones.shuffled(random)
            repeat(random.nextInt(4)) { changePhone(world) }
            if (chance(3)) changeDrive(world)
            if (chance(4)) world.time += random.nextLong(-30, 31) * 86_400_000
            if (chance(4)) {
                connect(world)
                val report = attempt(world) { world.check() }
                if (report?.list == ListStatus.INCOMPLETE) incompleteLists++
                if (report?.allMatch == true) {
                    matches++
                    val stored = world.stored().values.map(::sha256)
                    assertEquals("a match, but not on the drive", emptyList<String>(), covered[world].orEmpty().filter { it !in stored })
                }
            }
            run(world) {
                if (chance(3)) changeDrive(world)
                if (chance(4)) changePhone(world)
                if (chance(5)) run(other) {}
            }
        }
    }

    @Test
    fun `a complete result is true, whatever happens between the scan and Start`() {
        repeat(300) { seed ->
            try {
                History(seed).play()
            } catch (e: Throwable) {
                throw AssertionError("seed $seed: ${e.message}", e)
            }
        }
        println("two phones: $matches matches, $incompleteLists incomplete lists")
        println("two phones: $completeRuns complete ($excused with damage this phone could not know of), $changedRuns changed, $otherRuns others")
        assertTrue("$matches $incompleteLists", matches > 100 && incompleteLists > 100)
        assertTrue("$completeRuns $changedRuns $otherRuns", completeRuns > 1000 && changedRuns > 50 && otherRuns > 50)
    }
}
