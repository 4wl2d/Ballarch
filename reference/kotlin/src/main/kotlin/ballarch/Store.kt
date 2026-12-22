package ballarch

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.ObjectInputStream
import java.io.ObjectOutputStream
import java.io.ObjectStreamClass
import java.io.Serializable
import java.lang.reflect.Modifier
import java.nio.ByteBuffer
import java.nio.channels.ClosedByInterruptException
import java.nio.channels.FileChannel
import java.nio.channels.FileChannel.MapMode.READ_ONLY
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.TRUNCATE_EXISTING
import java.nio.file.StandardOpenOption.WRITE
import java.util.concurrent.CompletableFuture
import java.util.zip.CRC32
import kotlin.text.Charsets.UTF_8

/** The new value of one durable cell; a [value] of null means that the cell has its default again. */
class Change(val cells: String, val key: Any, val value: Any?)

/** Keeps durable cells. [commit] returns when all changes are durable, or throws; then the Ball stops. */
interface Store : AutoCloseable {
    /** Gives the last value of every durable cell. It may give older ones first. */
    fun load(each: (Change) -> Unit)

    /** [everything] lists all durable cells as they are after this commit, for a store that wants to compact itself. */
    fun commit(changes: List<Change>, everything: () -> Sequence<Change>)
    override fun close() {}

    /** Forgets everything when the process ends. */
    object None : Store {
        override fun load(each: (Change) -> Unit) {}
        override fun commit(changes: List<Change>, everything: () -> Sequence<Change>) {}
    }
}

/**
 * Turns keys and values into bytes. The Ball keeps answers, open calls and timers in records of its own, which are
 * `Serializable` and hold inputs, replies, requests, outcomes and what a call is about. A codec gets these records too. If it
 * hands them to [Default], everything in them has to be `Serializable`. A value that cannot be written stops the Ball.
 */
interface Codec {
    /** Writes one value, so that [read] can tell where it ends. */
    fun write(value: Any?, to: DataOutputStream)
    /** Reads one value. */
    fun read(from: DataInputStream): Any?

    /** Handles numbers, strings and `Serializable` classes. */
    object Default : Codec {
        override fun write(value: Any?, to: DataOutputStream) = when (value) {
            null -> to.writeByte(0)
            is Long -> { to.writeByte(1); to.writeLong(value) }
            is Int -> { to.writeByte(2); to.writeInt(value) }
            is String if UTF_8.newEncoder().canEncode(value) -> // half a character of two would become a question mark
                value.toByteArray().let { to.writeByte(3); to.writeInt(it.size); to.write(it) }
            else -> { to.writeByte(4); Output(to).run { writeObject(value); flush() } }
        }

        override fun read(from: DataInputStream): Any? = when (val tag = from.readByte().toInt()) {
            0 -> null
            1 -> from.readLong()
            2 -> from.readInt()
            3 -> String(from.readNBytes(from.readInt()))
            4 -> Input(from).readObject()
            else -> throw IOException("unknown tag $tag")
        }

        /** `Unit` is not `Serializable`, but a step or a port may well reply it. */
        private object UnitInFile : Serializable { private fun readResolve(): Any = Unit }

        /** The instance of a Kotlin `object`. A file holds a copy, and that is not equal to the original. */
        private val original = object : ClassValue<Any?>() {
            override fun computeValue(c: Class<*>): Any? {
                val made = c.declaredConstructors.singleOrNull()?.let { it.parameterCount == 0 && Modifier.isPrivate(it.modifiers) }
                if (made != true || !c.declaredFields.all { Modifier.isStatic(it.modifiers) || it.isSynthetic }) return null
                return c.declaredFields.find { it.name == "INSTANCE" && it.type == c && it.trySetAccessible() }?.get(null)
            }
        }

        private class Output(to: DataOutputStream) : ObjectOutputStream(to) {
            init { enableReplaceObject(true) }
            override fun replaceObject(o: Any?): Any? = if (o === Unit) UnitInFile else o
        }

        private class Input(from: DataInputStream) : ObjectInputStream(from) {
            init { enableResolveObject(true) }
            override fun resolveObject(o: Any?): Any? = if (o == null) null else original.get(o.javaClass) ?: o

            /** Finds the classes of the program even if the library has a class loader of its own. */
            override fun resolveClass(d: ObjectStreamClass): Class<*> =
                try { Class.forName(d.name, false, Thread.currentThread().contextClassLoader) } catch (_: ClassNotFoundException) { super.resolveClass(d) }

            /** A class with the same fields can be read, even if its functions have changed since. */
            override fun readClassDescriptor(): ObjectStreamClass {
                val then = super.readClassDescriptor()
                val now = try { ObjectStreamClass.lookup(resolveClass(then)) } catch (_: ClassNotFoundException) { null }
                fun fields(d: ObjectStreamClass) = d.fields.map { it.name to (it.typeString ?: it.typeCode) }
                return if (now != null && now.serialVersionUID != then.serialVersionUID && fields(now) == fields(then)) now else then
            }
        }
    }
}

/**
 * One append-only file: each commit is one record with a checksum, forced to the disk once. When the file has grown to
 * twice its compacted size (at least [compactAt] bytes), and at the first commit after a start if it is larger than
 * [compactAt], it is rewritten with the current values. A second file with the ending `.lock` keeps other processes out.
 */
class FileStore(log: Path, private val compactAt: Long = 64L shl 20, private val codec: Codec = Codec.Default) : Store {
    private val path = log.also { FileChannel.open(it, CREATE, WRITE).close() }.toRealPath() // a link to the log is the same log
    /** Has its own file, because compacting replaces the log. */
    private val lock = path.resolveSibling("${path.fileName}.lock")
    init { try { Files.createFile(lock) } catch (_: FileAlreadyExistsException) {} }
    private val mark = "ballarch ${lock.toRealPath()}"
    private val owner = own()
    private var file = try { FileChannel.open(path, CREATE, READ, WRITE).also { forceName() } } catch (e: Throwable) { release(); throw e }
    private var end = 0L // of the last whole record
    private var compacted = 0L

    /** Reads up to the first record that is not whole. A crash can leave one at the end; one in front of others is damage. */
    override fun load(each: (Change) -> Unit) {
        val size = file.size()
        end = 0
        DataInputStream(Files.newInputStream(path).buffered(1 shl 16)).use { all ->
            while (true) {
                val body = record(all, size - end) ?: break
                val d = DataInputStream(ByteArrayInputStream(body))
                repeat(d.readInt()) { each(Change(d.readUTF(), codec.read(d)!!, codec.read(d))) }
                end += HEAD + body.size
            }
        }
        if (recordAfter(end, size)) throw IOException("$path is damaged at byte $end")
        file.truncate(end).position(end)
    }

    private fun record(from: DataInputStream, left: Long): ByteArray? {
        if (left < HEAD) return null
        val length = from.readInt(); val crc = from.readLong()
        return if (length < 4 || length > left - HEAD) null else from.readNBytes(length).takeIf { crc(it, length) == crc }
    }

    /** Whether a whole record starts after [end]. In a large one many places look like the start of another, so the checksum comes last. */
    private fun recordAfter(end: Long, size: Long): Boolean {
        val rest = file.map(READ_ONLY, end, minOf(size - end, Int.MAX_VALUE.toLong()))
        return (1..rest.limit() - HEAD).any { at ->
            val length = rest.getInt(at)
            length in 9..rest.limit() - HEAD - at && plausible(rest, at, length) &&
                CRC32().run { update(rest.slice(at + HEAD, length)); value } == rest.getLong(at + 4)
        }
    }

    /** The upper half of a checksum is 0, a change takes 5 bytes or more, and the name that it starts with contains no 0. */
    private fun plausible(rest: ByteBuffer, at: Int, length: Int): Boolean {
        if (rest.getInt(at + 4) != 0 || rest.getInt(at + HEAD) !in 1..length / 5) return false
        val name = at + HEAD + 6; val key = name + (rest.getShort(name - 2).toInt() and 0xffff)
        return key < at + HEAD + length && (name until key).none { rest[it] == 0.toByte() }
    }

    override fun commit(changes: List<Change>, everything: () -> Sequence<Change>) {
        try { write(changes, everything) } catch (_: ClosedByInterruptException) {
            // An interrupt closes the channel that its thread is using. A thread that nobody interrupts does it again.
            CompletableFuture.runAsync({ reopen(); write(changes, everything) }, { Thread(it, "ballarch-file").start() }).join()
        }
    }

    private fun reopen() {
        file.close()
        file = FileChannel.open(path, READ, WRITE).truncate(end)
        file.position(end)
        forceName() // which may be what was interrupted
    }

    private fun write(changes: List<Change>, everything: () -> Sequence<Change>) {
        val size = append(file, changes)
        file.force(false)
        end += size
        if (end >= maxOf(compactAt, 2 * compacted)) compact(everything())
    }

    private fun compact(all: Sequence<Change>) {
        val temp = path.resolveSibling("${path.fileName}.new")
        val next = try { rewrite(temp, all) } catch (_: IOException) { compacted = end; return } // the commit is durable without it
        try { Files.move(temp, path, ATOMIC_MOVE) } catch (e: IOException) {
            if (Files.notExists(temp)) throw e // it was moved
            next.close(); Files.delete(temp); compacted = end; return
        }
        file.close()
        file = next
        end = Files.size(path)
        compacted = end
        forceName()
    }

    private fun rewrite(temp: Path, all: Sequence<Change>): FileChannel {
        val to = FileChannel.open(temp, CREATE, WRITE, TRUNCATE_EXISTING)
        try {
            try { Files.setPosixFilePermissions(temp, Files.getPosixFilePermissions(path)) } catch (_: UnsupportedOperationException) {}
            all.chunked(64).forEach { append(to, it) } // few, because values may be large
            to.force(true)
        } catch (e: IOException) { to.close(); Files.delete(temp); throw e }
        return to
    }

    private fun append(to: FileChannel, changes: List<Change>): Int {
        val bytes = Bytes()
        val d = DataOutputStream(bytes)
        repeat(HEAD) { d.writeByte(0) }
        d.writeInt(changes.size)
        for (c in changes) { d.writeUTF(c.cells); codec.write(c.key, d); codec.write(c.value, d) }
        val record = bytes.toBuffer()
        val length = record.limit() - HEAD
        record.putInt(0, length).putLong(4, crc(record.array(), length, HEAD))
        while (record.hasRemaining()) to.write(record)
        return record.limit()
    }

    /** Without this, a crash may take the name of a file whose contents were forced. */
    private fun forceName() = FileChannel.open(path.toAbsolutePath().parent, READ).use { it.force(true) }

    @Synchronized override fun close() { if (owner.isOpen) { file.close(); release() } }

    /**
     * Two processes writing one log would destroy it. A process loses the lock when it closes any channel of the file, so a
     * second store may not even open one. The property tells it, also in another class loader.
     */
    private fun own(): FileChannel {
        if (System.setProperty(mark, "open") != null) throw IOException("$path is in use")
        try {
            val f = FileChannel.open(lock, WRITE)
            if (f.tryLock() != null) return f
            f.close()
            throw IOException("$path is in use")
        } catch (e: Throwable) { System.clearProperty(mark); throw e }
    }

    private fun release() { owner.close(); System.clearProperty(mark) }

    private class Bytes : ByteArrayOutputStream(1024) { fun toBuffer(): ByteBuffer = ByteBuffer.wrap(buf, 0, count) }

    private companion object {
        const val HEAD = 12
        fun crc(b: ByteArray, length: Int, from: Int = 0) = CRC32().run { update(b, from, length); value }
    }
}
