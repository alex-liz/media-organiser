package io.github.alexliz.mediaorganiser.core.fake

import io.github.alexliz.mediaorganiser.core.DocId
import io.github.alexliz.mediaorganiser.core.Drive
import io.github.alexliz.mediaorganiser.core.DriveEntry
import io.github.alexliz.mediaorganiser.core.DriveError
import io.github.alexliz.mediaorganiser.core.DriveException
import io.github.alexliz.mediaorganiser.core.DriveOutput
import io.github.alexliz.mediaorganiser.core.Space
import java.io.InputStream
import java.io.OutputStream
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CountDownLatch

/** The contents of a drive. They survive when a [FakeDrive], which is one connection to it, ends. */
class FakeDisk(var freeBytes: Long = 1L shl 40, var maxFileBytes: Long = Long.MAX_VALUE) {
    /** Another disk with the same contents is another volume. */
    val volumeId = UUID.randomUUID().toString()

    internal sealed class Node(var name: String)
    internal class Folder(name: String) : Node(name) {
        val children = LinkedHashMap<String, Node>()
    }

    internal class File(name: String, var bytes: ByteArray = ByteArray(0)) : Node(name)

    internal val top = Folder("")

    internal fun node(path: String): Node? =
        path.split('/').filter { it.isNotEmpty() }.fold(top as Node?) { node, name ->
            (node as? Folder)?.children?.get(name.lowercase(Locale.ROOT))
        }

    internal fun folder(path: String): Folder =
        path.split('/').filter { it.isNotEmpty() }.fold(top) { folder, name ->
            folder.children.getOrPut(name.lowercase(Locale.ROOT)) { Folder(name) } as Folder
        }

    /** All files by path, folders excluded. */
    fun files(): Map<String, ByteArray> {
        val result = sortedMapOf<String, ByteArray>()
        fun visit(folder: Folder, prefix: String) {
            folder.children.values.forEach {
                when (it) {
                    is Folder -> visit(it, "$prefix${it.name}/")
                    is File -> result[prefix + it.name] = it.bytes
                }
            }
        }
        visit(top, "")
        return result
    }

    /** What someone would do with the drive connected to a computer. */
    fun put(path: String, bytes: ByteArray) {
        val name = path.substringAfterLast('/')
        folder(path.substringBeforeLast('/', "")).children[name.lowercase(Locale.ROOT)] = File(name, bytes)
    }

    fun delete(path: String) {
        folder(path.substringBeforeLast('/', "")).children.remove(path.substringAfterLast('/').lowercase(Locale.ROOT))!!
    }

    fun moveOnComputer(from: String, to: String) {
        put(to, files().getValue(from))
        delete(from)
    }

    /** What a sudden disconnect can do to data that was already reported as saved: same size, wrong contents. */
    fun loseContents(path: String) = put(path, ByteArray(files().getValue(path).size))
}

/** The process was killed. An Error, so that no recovery code runs by catching it. */
class ProcessStopped : Error()

sealed interface Fault {
    data class Fail(val error: DriveError) : Fault

    /** The operation takes effect and then reports a failure. */
    data class FailAfter(val error: DriveError) : Fault
    data object StopProcess : Fault
    data object StopProcessAfter : Fault

    /** The drive is gone from this call on. */
    data object Disappear : Fault

    /** Open files are dead but the drive is already back, so that other calls work again. */
    data object DisappearAndReturn : Fault
    class Block(val entered: CountDownLatch, val release: CountDownLatch) : Fault
}

/** One storage call: [number] counts from 1. */
data class Call(val number: Int, val name: String, val path: String)

/**
 * One connection to a [FakeDisk]. Behaves like Android's provider at its least helpful: document IDs are paths
 * and so change on rename and move, names are case-insensitive, and a taken name is silently replaced.
 */
class FakeDrive(val disk: FakeDisk, rootPath: String = "") : Drive {
    override val root = DocId(rootPath)

    /** As on Android, where every document ID begins with that of the volume. */
    override val place = DocId("${disk.volumeId}:$rootPath")
    var fault: (Call) -> Fault? = { null }
    var corruptReadBack: (String) -> Boolean = { false }
    var listsAsEmpty: (String) -> Boolean = { false }
    var refusesLarge = false

    /** As SafDrive does while it watches its connection: a drive that was away never counts as present again. */
    var noticesReturn = false

    /** The drive was just pulled out, but [isPresent] does not know it yet. */
    var isLeaving = false
    val calls = ArrayList<Call>()

    /** Files whose contents were read to the end on this connection, whatever the app made of them. */
    val readToEnd = HashSet<String>()

    /** Writes that break the safety rules. Must stay empty. */
    val violations = ArrayList<String>()

    @Volatile
    var openFiles = 0
        private set
    var mutations = 0
        private set
    private var gone = false
    private var stopped = false
    private var connection = 0

    private fun <T> call(name: String, path: String, openedIn: Int? = null, mutates: Boolean = false, effect: () -> T): T {
        if (stopped) throw ProcessStopped()
        val call = Call(calls.size + 1, name, path).also { calls += it }
        if (gone) throw DriveException(DriveError.GONE, "gone")
        val changing = { if (mutates) mutations++; effect() }
        when (val fault = fault(call)) {
            null -> Unit
            is Fault.Fail -> throw DriveException(fault.error, "fake ${fault.error} at $call")
            is Fault.FailAfter -> {
                if (!name.startsWith("open")) changing() // a file that failed to open is not open
                throw DriveException(fault.error, "fake ${fault.error} after $call")
            }
            Fault.StopProcess -> {
                stopped = true
                throw ProcessStopped()
            }
            Fault.StopProcessAfter -> {
                changing()
                stopped = true
                throw ProcessStopped()
            }
            Fault.Disappear -> {
                gone = true
                throw DriveException(DriveError.GONE, "gone")
            }
            Fault.DisappearAndReturn -> connection++
            is Fault.Block -> {
                fault.entered.countDown()
                fault.release.await()
            }
        }
        if (openedIn != null && openedIn != connection) throw DriveException(DriveError.IO, "dead file")
        return changing()
    }

    private fun child(parent: String, name: String) = if (parent.isEmpty()) name else "$parent/$name"
    private fun entry(path: String, node: FakeDisk.Node) = DriveEntry(
        DocId(path), node.name, node is FakeDisk.Folder, (node as? FakeDisk.File)?.bytes?.size?.toLong() ?: 0,
    )

    private fun folder(id: DocId) = disk.node(id.value) as? FakeDisk.Folder ?: throw ioError("no folder ${id.value}")
    private fun file(id: DocId) = disk.node(id.value) as? FakeDisk.File ?: throw ioError("no file ${id.value}")
    private fun ioError(message: String) = DriveException(DriveError.IO, message)
    private fun inIncoming(path: String) = "/.media-organiser/incoming/" in "/$path"
    private fun inRuns(path: String) = "/.media-organiser/runs/" in "/$path"
    private fun requireSafe(ok: Boolean, what: String) {
        if (!ok) violations += what
    }

    private fun freeName(folder: FakeDisk.Folder, name: String): String {
        val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
        return generateSequence(0) { it + 1 }
            .map { if (it == 0) name else "${name.substring(0, dot)} ($it)${name.substring(dot)}" }
            .first { it.lowercase(Locale.ROOT) !in folder.children }
    }

    override fun isPresent(): Boolean =
        try {
            call("isPresent", "") { !(noticesReturn && connection > 0) }
        } catch (_: DriveException) {
            false
        }

    override fun isStillPresent() = isPresent() && !isLeaving

    override fun list(folder: DocId) = call("list", folder.value) {
        if (listsAsEmpty(folder.value)) emptyList()
        else folder(folder).children.values.map { entry(child(folder.value, it.name), it) }
    }

    override fun find(folder: DocId, name: String) = call("find", child(folder.value, name)) {
        (disk.node(folder.value) as? FakeDisk.Folder)?.children?.get(name.lowercase(Locale.ROOT))
            ?.let { entry(child(folder.value, it.name), it) }
    }

    override fun createFolder(parent: DocId, name: String) =
        call("createFolder", child(parent.value, name), mutates = true) {
            create(parent, name) { FakeDisk.Folder(it) }
        }

    override fun createFile(parent: DocId, name: String) =
        call("createFile", child(parent.value, name), mutates = true) {
            val path = child(parent.value, name)
            requireSafe(inIncoming(path) || inRuns(path), "create $path")
            create(parent, name) { FakeDisk.File(it) }
        }

    private fun create(parent: DocId, name: String, make: (String) -> FakeDisk.Node): DriveEntry {
        val folder = folder(parent)
        val actual = freeName(folder, name)
        val node = make(actual)
        folder.children[actual.lowercase(Locale.ROOT)] = node
        if (actual != name) throw DriveException(DriveError.NAME_TAKEN, "became $actual")
        return entry(child(parent.value, actual), node)
    }

    override fun openRead(id: DocId): InputStream = call("openRead", id.value) {
        val file = file(id)
        val openedIn = connection
        openFiles++
        object : InputStream() {
            private var position = 0
            private var open = true
            override fun read(): Int = throw UnsupportedOperationException()
            override fun read(b: ByteArray, off: Int, len: Int): Int = call("read", id.value, openedIn) {
                val bytes = file.bytes
                if (position >= bytes.size) {
                    readToEnd += id.value
                    return@call -1
                }
                val n = minOf(len, bytes.size - position)
                bytes.copyInto(b, off, position, position + n)
                if (position == 0 && corruptReadBack(id.value)) b[off] = (b[off] + 1).toByte()
                position += n
                n
            }

            override fun close() {
                if (open) openFiles--
                open = false
            }
        }
    }

    override fun openWrite(id: DocId): DriveOutput = call("openWrite", id.value) {
        val file = file(id)
        requireSafe(file.bytes.isEmpty(), "overwrite ${id.value}")
        requireSafe(inIncoming(id.value) || inRuns(id.value), "write ${id.value}")
        val openedIn = connection
        openFiles++
        object : DriveOutput {
            private var open = true
            override val stream = object : OutputStream() {
                override fun write(b: Int) = throw UnsupportedOperationException()
                override fun write(b: ByteArray, off: Int, len: Int) =
                    call("write", id.value, openedIn, mutates = true) {
                        if (file.bytes.size + len.toLong() > disk.maxFileBytes) {
                            throw DriveException(DriveError.FILE_TOO_LARGE, "too large")
                        }
                        if (len > disk.freeBytes) throw DriveException(DriveError.FULL, "full")
                        disk.freeBytes -= len
                        file.bytes += b.copyOfRange(off, off + len)
                    }
            }

            override fun sync() = call("sync", id.value, openedIn) {}

            override fun close() {
                if (!open) return
                open = false
                openFiles--
                call("close", id.value) {}
            }
        }
    }

    override fun rename(id: DocId, newName: String) = call("rename", id.value, mutates = true) {
        requireSafe(inIncoming(id.value), "rename ${id.value}")
        val parent = id.value.substringBeforeLast('/', "")
        val folder = folder(DocId(parent))
        val node = folder.children.remove(id.value.substringAfterLast('/').lowercase(Locale.ROOT)) ?: throw ioError("gone")
        val actual = freeName(folder, newName)
        node.name = actual
        folder.children[actual.lowercase(Locale.ROOT)] = node
        if (actual != newName) throw DriveException(DriveError.NAME_TAKEN, "became $actual")
        entry(child(parent, actual), node)
    }

    override fun move(id: DocId, from: DocId, to: DocId) = call("move", id.value, mutates = true) {
        requireSafe(inIncoming(id.value), "move ${id.value}")
        val key = id.value.substringAfterLast('/').lowercase(Locale.ROOT)
        val source = folder(from)
        val target = folder(to)
        val node = source.children[key] ?: throw ioError("gone")
        if (key in target.children) throw DriveException(DriveError.NAME_TAKEN, "exists")
        source.children.remove(key)
        target.children[key] = node
        entry(child(to.value, node.name), node)
    }

    override fun deleteFile(id: DocId) = call("deleteFile", id.value, mutates = true) {
        requireSafe(inIncoming(id.value), "delete ${id.value}")
        file(id)
        folder(DocId(id.value.substringBeforeLast('/', ""))).children
            .remove(id.value.substringAfterLast('/').lowercase(Locale.ROOT))
        Unit
    }

    override fun space(fileOnDrive: DocId) = call("space", fileOnDrive.value) {
        file(fileOnDrive)
        Space(disk.freeBytes, 4096)
    }

    override fun refusesLargeFiles(probe: DocId) = call("refusesLargeFiles", probe.value) {
        file(probe)
        refusesLarge
    }
}
