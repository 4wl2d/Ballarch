package ballarch

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.APPEND
import java.nio.file.attribute.PosixFilePermissions
import java.util.SplittableRandom
import kotlin.concurrent.thread
import kotlin.test.*

private data class Tag(val names: Set<String>) : java.io.Serializable

private object Notes : Module("notes") {
    private val tags = cell<Int, Tag>("tags", Tag(emptySet()))
    private val count = cell<String, Int>("count", 0, Merge.Sum)
    private val memory = cell<Int, Int>("memory", 0, durable = false)
    val put = step<Pair<Int, String>, Unit>("put") {
        val t = update(tags) { it.first }; val n = merge(count) { "n" }; val m = set(memory) { it.first }
        decide { t.value = Tag(t.value.names + it.second); n += 1; m to 1 }
    }
    val drop = step<Int, Unit>("drop") { val t = set(tags) { it }; decide { t to Tag(emptySet()) } }
    val all = step<Unit, Map<Int, Tag>>("all") { val t = readAll(tags); decide { t.entries.toMap().toSortedMap() } }
    private val entries = cell<Pair<String, Int>, String>("entries", "", group = { it.first })
    val write = step<Triple<String, Int, String>, Unit>("write") { set(entries, { it.first to it.second }) { it.third } }
    val entry = query("entry", entries)
    val page = step<String, List<String>>("page") { val e = readAll(entries) { it }; decide { e.entries.sortedBy { it.first.second }.map { it.second }.toList() } }
    val state = step<Unit, Pair<Int, Int>>("state") { val n = read(count) { "n" }; val m = readAll(memory); decide { n.value to m.entries.count() } }
}

/** Says whether a log can be opened. The test calls it in another process and in another class loader. */
internal object Opener {
    @JvmStatic fun opens(file: Path) =
        try { FileStore(file).close(); true } catch (e: IOException) { if ("in use" in e.message!!) false else throw e }
    @JvmStatic fun main(args: Array<String>) = println(opens(Path.of(args[0])))
}

private sealed class State(val label: String) : java.io.Serializable
private object Paid : State("paid")
private object Free : State("free"), CharSequence by "free"
private class Rate(val of: State) : java.io.Serializable { companion object { @JvmField val INSTANCE = Rate(Paid) } }
private open class Named(val name: String) : java.io.Serializable
private class Conf(name: String) : Named(name) { companion object { @JvmField val INSTANCE = Conf("standard") } }

private data class Event(val seats: Int) : java.io.Serializable
private data class Event2(val seats: Int, val hall: String) : java.io.Serializable

class StoreTest {
    private val dir: Path = Files.createTempDirectory("ballarch")
    private val file = dir.resolve("notes.log")
    private fun open(compactAt: Long = 1L shl 20) = Ball(Notes, store = FileStore(file, compactAt))
    /** Whether the file has one record. */
    private fun rewritten() = java.nio.ByteBuffer.wrap(Files.readAllBytes(file)).let { it.getInt(0) + 12 == it.limit() }
    @AfterTest fun clean() { dir.toFile().deleteRecursively() }

    @Test fun `values survive, volatile cells do not`() {
        open().use { b -> for (i in 0 until 100) b.run(Notes.put, i % 10 to "t$i"); b.run(Notes.drop, 3) }
        open().use { b ->
            val all = (b.run(Notes.all, Unit) as Accepted).value
            assertEquals((0..9).toSet() - 3, all.keys)
            assertEquals(setOf("t4", "t14", "t24", "t34", "t44", "t54", "t64", "t74", "t84", "t94"), all[4]!!.names)
            assertEquals(Accepted(100 to 0), b.run(Notes.state, Unit))
        }
    }

    @Test fun `every torn end is cut off, damage before the end is reported`() {
        open().use { b -> repeat(4) { b.run(Notes.put, it to "t") }; b.run(Notes.put, 5 to "long".repeat(50)) }
        val whole = Files.readAllBytes(file)
        var last = -1
        for (n in whole.size - 600 until whole.size step 3) {
            Files.write(file, whole.copyOf(n))
            open().use { b -> val c = (b.run(Notes.state, Unit) as Accepted).value.first; assertTrue(c >= last, "$n bytes: $c"); last = c; b.run(Notes.put, 77 to "after"); }
            open().use { b -> assertEquals(last + 1, (b.run(Notes.state, Unit) as Accepted).value.first) }
        }
        assertEquals(4, last)
        for (at in listOf(0, 3, 5, 40)) { // the length, the checksum and the body of the first record
            Files.write(file, whole.copyOf().also { it[at] = (it[at] + 1).toByte() })
            assertTrue("damaged at byte 0" in assertFailsWith<IOException>("byte $at") { open() }.message!!)
        }
        for (more in listOf(ByteArray(5), ByteArray(500), ByteArray(500) { 1 })) { // what a file system may leave after a crash
            Files.write(file, whole + more)
            open().use { b -> assertEquals(5, (b.run(Notes.state, Unit) as Accepted).value.first) }
            assertEquals(whole.size.toLong(), Files.size(file))
        }
    }

    @Test fun `a step without a reply can have a key`() {
        repeat(2) { open().use { b -> assertEquals(Accepted(Unit), b.run(Notes.put, 1 to "a", Once("k"))) } }
        open().use { b -> assertEquals(Accepted(1 to 0), b.run(Notes.state, Unit)) }
    }

    @Test fun `cells of a module that is away are kept`() {
        val other = object : Module("other") { private val n = cell<Int, Int>("n", 0, Merge.Sum); val add = step<Int, Unit>("add") { merge(n, { 1 }) { it } } }
        open().use { it.run(Notes.put, 1 to "a"); it.run(Notes.put, 2 to "b"); it.run(Notes.drop, 2) }
        val size = Files.size(file)
        Ball(other, store = FileStore(file, compactAt = 1)).use { it.run(other.add, 1) }
        assertTrue(Files.size(file) < size, "it was compacted")
        open().use { assertEquals(Accepted<Map<Int, Tag>>(mapOf(1 to Tag(setOf("a")))), it.run(Notes.all, Unit)) }
    }

    /** Java gives a class a new version for every new function. */
    @Test fun `a class can be read as long as its fields are the same`() {
        val bytes = java.io.ByteArrayOutputStream().also { Codec.Default.write(Tag(setOf("a")), DataOutputStream(it)) }.toByteArray()
        fun read(b: ByteArray) = Codec.Default.read(DataInputStream(b.inputStream()))
        fun at(word: String) = String(bytes, Charsets.ISO_8859_1).indexOf(word) + word.length
        val version = at("ballarch.Tag")
        bytes[version] = (bytes[version] + 1).toByte()
        assertEquals(Tag(setOf("a")), read(bytes))
        val field = at("names") - 1
        bytes[field] = 'z'.code.toByte()
        assertFailsWith<java.io.InvalidClassException> { read(bytes) }
    }

    @Test fun `the file is compacted and stays the same`() {
        open(compactAt = 4_000).use { b -> repeat(300) { b.run(Notes.put, it % 7 to "t${it % 5}") } }
        assertTrue(Files.size(file) < 12_000, "${Files.size(file)}")
        open().use { b -> assertEquals(Accepted(300 to 0), b.run(Notes.state, Unit)); assertEquals(7, (b.run(Notes.all, Unit) as Accepted).value.size) }
    }

    /** The file is rewritten when it has doubled, and not at every commit. */
    @Test fun `compaction is rare`() {
        open(compactAt = 1).use { b ->
            b.run(Notes.put, 1 to "long".repeat(500))
            assertTrue(rewritten())
            assertTrue((1..100).count { b.run(Notes.put, 2 to "t"); rewritten() } in 1..5)
        }
    }

    @Test fun `a group is read alone, also after a restart`() {
        open().use { b ->
            for (i in 0 until 6) b.run(Notes.write, Triple(if (i % 2 == 0) "even" else "odd", i, "n$i"))
            b.run(Notes.write, Triple("even", 2, "again")); b.run(Notes.write, Triple("even", 4, ""))
            assertEquals(Accepted(listOf("n0", "again")), b.run(Notes.page, "even"))
        }
        open().use { b ->
            assertEquals(Accepted(listOf("n0", "again")), b.run(Notes.page, "even"))
            assertEquals(Accepted(listOf("n1", "n3", "n5")), b.run(Notes.page, "odd"))
            assertEquals(Accepted(emptyList()), b.run(Notes.page, "none"))
        }
    }

    @Test fun `a group has the cells that differ from the default, whatever came and went`() {
        val random = SplittableRandom(1); val expected = HashMap<String, java.util.TreeMap<Int, String>>()
        val w = World(); fun start() = w.ball(Notes).also { b -> b.watch(Notes.entry, "g0" to 5) { } } // which holds on to one cell
        var b = start()
        repeat(3_000) {
            val who = "g${random.nextInt(3)}"; val at = random.nextInt(20); val what = if (random.nextInt(3) > 0) "" else "n$it"
            b.run(Notes.write, Triple(who, at, what))
            expected.getOrPut(who) { java.util.TreeMap() }.let { if (what == "") it.remove(at) else it[at] = what }
            if (it % 500 == 499) b = start()
            assertEquals(Accepted(expected.getValue(who).values.toList()), b.run(Notes.page, who))
        }
        Traces.keep("notes", b.manifest, w.trace)
    }

    @Test fun `the World writes values as a file does`() {
        val m = object : Module("m") { private val any = cell<Int, Any?>("any", null); val put = step<Any, Unit>("put") { set(any, { 1 }) { it } } }
        val w = World(); val b = w.ball(m)
        b.run(m.put, Tag(emptySet()))
        assertFailsWith<IllegalStateException> { b.run(m.put, Any()) } // it is not serializable
        Traces.keep("any", b.manifest, w.trace)
    }

    @Test fun `a file has one owner`() {
        for (compactAt in listOf(1L shl 20, 1L)) open(compactAt).use { b -> b.run(Notes.put, 1 to "a"); assertFailsWith<IOException> { open() } }
        open().close()
    }

    @Test fun `a link to a log is the same log`() {
        val link = Files.createSymbolicLink(dir.resolve("current.log"), file.fileName)
        for (made in listOf(false, true)) FileStore(if (made) file else link).use { assertFailsWith<IOException> { FileStore(if (made) link else file) } }
        repeat(9) { Ball(Notes, store = FileStore(link, compactAt = 1)).use { b -> b.run(Notes.put, 1 to "t") } }
        assertTrue(rewritten() && Files.isSymbolicLink(link))
        open().use { b -> assertEquals(Accepted(9 to 0), b.run(Notes.state, Unit)) }
    }

    @Test fun `a compacted log keeps its permissions, and no record of it is large`() {
        Files.createFile(file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
        open(compactAt = 1).use { b -> repeat(200) { b.run(Notes.put, it to "t".repeat(1000)) } }
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)))
        assertTrue(java.nio.ByteBuffer.wrap(Files.readAllBytes(file)).getInt(0) in 60_000..90_000)
    }

    /** A folder has taken the name of the log. */
    @Test fun `if the log cannot be replaced it grows`() {
        open(compactAt = 1).use { b ->
            Files.delete(file); Files.createDirectory(file)
            repeat(50) { assertEquals(Accepted(Unit), b.run(Notes.put, 1 to "t")) }
            assertEquals(Accepted(50 to 1), b.run(Notes.state, Unit))
        }
        assertFalse(Files.exists(dir.resolve("notes.log.new")))
    }

    private val classes = System.getProperty("java.class.path")
    private fun opensElsewhere(): Boolean {
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val p = ProcessBuilder(java, "-cp", classes, "ballarch.Opener", "$file").redirectErrorStream(true).start()
        return p.inputReader().readText().let { said -> assertEquals(0, p.waitFor(), said); said.trim().toBooleanStrict() }
    }

    /** A process loses its lock when it closes any channel of the file, also that of an attempt that was refused. */
    @Test fun `a second store in a process does not let another process in`() {
        val old = FileStore(file); old.close()
        open().use {
            assertFailsWith<IOException> { open() }
            old.close()
            assertFailsWith<IOException> { open() }
            URLClassLoader(classes.split(File.pathSeparator).map { File(it).toURI().toURL() }.toTypedArray(), null).use { other ->
                assertEquals(false, other.loadClass("ballarch.Opener").getMethod("opens", Path::class.java).invoke(null, file))
            }
            assertFalse(opensElsewhere())
        }
        assertTrue(opensElsewhere())
    }

    @Test fun `a Ball that does not start gives its file back`() {
        assertFailsWith<IllegalArgumentException> { Ball(Notes, Notes, store = FileStore(file)) }
        open().close()
        val folder = Files.createDirectory(dir.resolve("other"))
        assertFailsWith<IOException> { FileStore(folder) }
        Files.delete(folder)
        FileStore(folder).close()
    }

    /** The interrupt comes while the thread writes the log, or the second file. */
    @Test fun `an interrupt of a caller does not stop the Ball`() {
        var left = 0
        val codec = object : Codec by Codec.Default {
            override fun write(value: Any?, to: DataOutputStream) {
                if (--left == 0) Thread.currentThread().interrupt()
                Codec.Default.write(value, to)
            }
        }
        for (n in 1..12) Ball(Notes, store = FileStore(file, compactAt = 1, codec = codec)).use { b ->
            left = n
            repeat(3) { assertEquals(Accepted(Unit), b.run(Notes.put, n to "t$it")) }
            assertTrue(Thread.interrupted(), "$n: the caller still sees it")
        }
        open().use { b ->
            assertEquals(Accepted(36 to 0), b.run(Notes.state, Unit))
            assertEquals((1..12).associateWith { Tag(setOf("t0", "t1", "t2")) }, (b.run(Notes.all, Unit) as Accepted).value)
        }
    }

    /** As `take` makes it from a text with an emoji. */
    @Test fun `a string with half a character stays the same`() {
        val key = "Happy birthday \uD83D\uDE00".take(16)
        repeat(2) { open().use { b -> assertEquals(Accepted(Unit), b.run(Notes.write, Triple(key, 1, key), Once(key))) } }
        open().use { b ->
            assertEquals(Accepted(Unit), b.run(Notes.write, Triple(key, 1, "again")))
            assertEquals(Accepted(Unit), b.run(Notes.write, Triple(key, 1, key), Once(key)))
            assertEquals(Accepted("again"), b.run(Notes.entry, key to 1))
            assertEquals(Accepted(""), b.run(Notes.entry, key.dropLast(1) + "?" to 1))
        }
    }

    @Test fun `an object is the same after a restart, and nothing else becomes one`() {
        fun again(v: Any?): Any? {
            val bytes = java.io.ByteArrayOutputStream()
            Codec.Default.write(v, DataOutputStream(bytes))
            return Codec.Default.read(DataInputStream(bytes.toByteArray().inputStream()))
        }
        for (o in listOf(Paid, Free)) assertSame(o, again(o))
        assertSame(Paid, (again(Rate(Paid)) as Rate).of)
        assertEquals(listOf(Paid, Unit), again(listOf(Paid, Unit)))
        assertEquals("night", (again(Conf("night")) as Conf).name)
    }

    @Test fun `a key without a group changes nothing`() {
        val m = object : Module("m") {
            private val lines = cell<String, Int>("lines", 0, group = { it.split("/")[1] })
            val put = step<Pair<String, Int>, Unit>("put") { set(lines, { it.first }) { it.second } }
            val all = step<Unit, Int>("all") { val a = readAll(lines); decide { a.entries.count() } }
        }
        fun start() = Ball(m, store = FileStore(file))
        start().use { b ->
            repeat(2) { assertFailsWith<IndexOutOfBoundsException> { b.run(m.put, "bread" to 2) } }
            assertFailsWith<IndexOutOfBoundsException> { b.run(m.put, "bread" to 0) }
            b.run(m.put, "a/b" to 1)
        }
        start().use { assertEquals(Accepted(1), it.run(m.all, Unit)) }
    }

    /** The folder has the name of the second file, so that it cannot be written. */
    @Test fun `without room for a second file the log grows`() {
        val second = Files.createDirectory(dir.resolve("notes.log.new"))
        for (start in 1..3) open(compactAt = 1).use { b -> repeat(50) { b.run(Notes.put, 1 to "t") } }
        assertFalse(rewritten())
        Files.delete(second)
        open(compactAt = 1).use { b -> b.run(Notes.put, 1 to "t"); assertEquals(Accepted(151 to 1), b.run(Notes.state, Unit)) }
        assertTrue(rewritten())

        var writes = 0
        val full = object : Codec by Codec.Default {
            override fun write(value: Any?, to: DataOutputStream) {
                if (value == Tag(setOf("new")) && ++writes == 2) throw IOException("full")
                Codec.Default.write(value, to)
            }
        }
        Ball(Notes, store = FileStore(file, compactAt = 1, codec = full)).use { b ->
            b.run(Notes.put, 2 to "new"); b.run(Notes.put, 3 to "t")
        }
        assertEquals(2, writes)
        assertFalse(Files.exists(second), "half a file takes no room")
        open().use { b -> assertEquals(Accepted(153 to 0), b.run(Notes.state, Unit)) }
    }

    @Test fun `a large record that is torn is found fast`() {
        val m = object : Module("m") {
            private val c = cell<Int, Long>("c", 0)
            private val put = step<Int, Unit>("put") { set(c, { it }) { it + 1L } }
            val fill = step<Int, Unit>("fill") { val each = includeEach(put) { 0 until it }; decide { each() } }
            val count = step<Unit, Int>("count") { val all = readAll(c); decide { all.entries.count() } }
        }
        Ball(m, store = FileStore(file)).use { it.run(m.fill, 3); it.run(m.fill, 300_000) }
        java.io.RandomAccessFile(file.toFile(), "rw").use { it.setLength(it.length() - 1) }
        val start = System.nanoTime()
        Ball(m, store = FileStore(file)).use { assertEquals(Accepted(3), it.run(m.count, Unit)) }
        val millis = (System.nanoTime() - start) / 1_000_000
        assertTrue(millis < 3_000, "$millis ms")
    }

    /** Release 1 has [Event], release 2 adds a field. The old class and its kind stay until all keys have moved. */
    @Test fun `a changed class moves to a new kind`() {
        class First : Module("events") {
            private val events = cell<String, Event?>("events", null)
            val put = step<Pair<String, Event>, Unit>("put") { set(events, { it.first }) { it.second } }
        }
        class Second : Module("events") {
            private val old = cell<String, Event?>("events", null)
            private val events = cell<String, Event2?>("events2", null)
            val rest = step<Unit, List<String>>("rest") { val all = readAll(old); decide { all.entries.map { it.first }.toList() } }
            val move = step<String, Unit>("move") {
                val from = update(old) { it }; val to = set(events) { it }
                decide { from.value?.let { e -> to to Event2(e.seats, "main"); from.value = null } }
            }
            val get = query("get", events)
        }
        val first = First()
        Ball(first, store = FileStore(file)).use { b -> for (id in listOf("rock", "jazz")) b.run(first.put, id to Event(id.length)) }
        val m = Second(); val moved = ArrayList<Int>()
        repeat(2) {
            Ball(m, store = FileStore(file)).use { b ->
                val rest = (b.run(m.rest, Unit) as Accepted).value.onEach { b.run(m.move, it) }
                moved += rest.size
                assertEquals<Reply<Event2?>>(Accepted(Event2(4, "main")), b.run(m.get, "jazz"))
            }
        }
        assertEquals(listOf(2, 0), moved)
    }

    @Test fun `a failing store stops the Ball and claims nothing`() {
        var fail = false
        val b = Ball(Notes, store = object : Store by Store.None { override fun commit(changes: List<Change>, everything: () -> Sequence<Change>) { if (fail) throw IOException("full") } })
        b.run(Notes.put, 1 to "a")
        fail = true
        assertTrue("unknown" in assertFailsWith<IllegalStateException> { b.run(Notes.put, 2 to "b") }.message!!)
        fail = false
        assertTrue("stopped" in assertFailsWith<IllegalStateException> { b.run(Notes.put, 3 to "c") }.message!!)
        assertEquals(1, (b.run(Notes.all, Unit) as Accepted).value.size)
    }
}

private object Till : Module("till") {
    private val balance = cell<Int, Long>("balance", 100, Merge.LongSum)
    val pay = step<Triple<Int, Int, Long>, Long>("pay") {
        val from = update(balance) { it.first }; val to = merge(balance) { it.second }
        decide { if (from.value < it.third) refuse("funds"); from.value -= it.third; from.value.also { _ -> to += it.third } }
    }
    val moved = step<Unit, Long>("moved") { val all = readAll(balance); decide { all.entries.sumOf { it.second - 100 } } }
    val two = step<Pair<Int, Int>, Long>("two") { val a = read(balance) { it.first }; val b = read(balance) { it.second }; decide { a.value + b.value } }
}

/** Runs [each] on its own thread, and fails if one of them does. */
private fun together(vararg each: () -> Unit) {
    val bad = java.util.concurrent.CopyOnWriteArrayList<Throwable>()
    each.map { thread { try { it() } catch (e: Throwable) { bad += e } } }.forEach { it.join() }
    bad.firstOrNull()?.let { throw it }
}

class ConcurrencyTest {
    @Test fun `threads never see or make half a step`() {
        val lines = java.util.Collections.synchronizedList(ArrayList<String>())
        val b = Ball(Till, trace = { lines += it })
        together(*Array(6) { t -> {
            val r = SplittableRandom(t.toLong())
            repeat(3_000) {
                if (t < 4) b.run(Till.pay, Triple(r.nextInt(4), r.nextInt(4), r.nextLong(60)))
                else if (it % 2 == 0) assertEquals(Accepted(0L), b.run(Till.moved, Unit))
                else b.run(Till.two, 1 to 2)
            }
        } })
        assertEquals(Accepted(0L), b.run(Till.moved, Unit))
        assertTrue(lines.any { "\"refused\"" in it } && lines.any { "\"at\"" in it })
        b.close()
        Traces.keep("threads", b.manifest, lines)
    }

    /** One of two cells in a group has a value at any time, so nodes come and go while readers and a watcher look. */
    @Test fun `a group is whole while its cells come and go`() {
        val m = object : Module("m") {
            private val one = cell<Pair<Int, Int>, Int>("one", 0, group = { it.first })
            val turn = step<Pair<Int, Int>, Unit>("turn") {
                val here = set(one) { it.first to it.second % 2 }; val there = set(one) { it.first to (it.second + 1) % 2 }
                decide { here to it.second; there to 0 }
            }
            val group = step<Int, List<Int>>("group") { val g = readAll(one) { it }; decide { g.entries.map { it.second }.toList() } }
            val left = step<Int, Int>("left") { val a = read(one) { it to 0 }; decide { a.value } }
        }
        val lines = java.util.Collections.synchronizedList(ArrayList<String>())
        val b = Ball(m, trace = { lines += it })
        for (g in 0..1) b.run(m.turn, g to 1)
        val shown = java.util.concurrent.CopyOnWriteArrayList<Reply<Any>>()
        val watches = listOf(b.watch(m.group, 0, shown::add), b.watch(m.left, 0, shown::add))
        val writers = java.util.concurrent.CountDownLatch(2)
        val write = { g: Int -> { for (n in 2..3_000) b.run(m.turn, g to n); writers.countDown() } }
        val read = { g: Int -> { while (writers.count > 0) assertEquals(1, (b.run(m.group, g) as Accepted).value.size) } }
        together(write(0), write(1), read(0), read(1))
        val end = System.nanoTime() + 5_000_000_000
        while ((Accepted(listOf(3_000)) !in shown || shown.last { (it as Accepted).value is Int } != Accepted(3_000)) && System.nanoTime() < end) Thread.sleep(2)
        assertEquals(setOf(1), shown.mapNotNull { ((it as Accepted).value as? List<*>)?.size }.toSet())
        assertEquals<Reply<Any>>(Accepted(3_000), shown.last { (it as Accepted).value is Int }, "the last change is never skipped")
        watches.forEach { it.close() }
        b.close()
        Traces.keep("group", b.manifest, lines)
    }

    @Test fun `a group that grows shows all of a step or nothing of it`() {
        val m = object : Module("m") {
            private val all = cell<Pair<Int, Int>, Int>("all", 0, group = { it.first })
            val add = step<Int, Unit>("add") { set(all, { 0 to 2 * it }) { 1 }; set(all, { 0 to 2 * it + 1 }) { 1 } }
            val count = step<Unit, Int>("count") { val a = readAll(all) { 0 }; decide { a.entries.count() } }
        }
        repeat(20) {
            val b = Ball(m); var last = 0
            val writer = thread { for (n in 1..1_000) b.run(m.add, n) }
            while (writer.isAlive) (b.run(m.count, Unit) as Accepted).value.let { assertTrue(it % 2 == 0 && it >= last, "$it after $last"); last = it }
            assertEquals(Accepted(2_000), b.run(m.count, Unit))
        }
    }

    @Test fun `a group can be read while it grows`() {
        val cells = object : Module("m") { val all = cell<Int, Int>("all", 0) }.all
        repeat(2_000) {
            val g = Group()
            val writer = thread { for (i in 0 until 1_000) g.add(Node(cells, i, 0)) }
            do { val end = !writer.isAlive; val seen: List<Node?> = g.all(); assertEquals(seen.indices.toList(), seen.map { it?.key }) } while (!end)
        }
    }

    @Test fun `callers that wait while the Ball is closed are told`() {
        val inside = java.util.concurrent.CountDownLatch(1); val hold = java.util.concurrent.CountDownLatch(1)
        val b = Ball(Till, trace = { if (it.startsWith("{\"cells\"")) { inside.countDown(); hold.await() } })
        val closer = thread { b.close() }
        inside.await()
        val told = java.util.concurrent.atomic.AtomicInteger()
        val callers = (0 until 4).map { i -> thread { try { b.run(Till.pay, Triple(1, 2, 1L)) } catch (e: IllegalStateException) { told.incrementAndGet() } } }
        Thread.sleep(50) // longer than they stay awake
        hold.countDown(); closer.join(); callers.forEach { it.join(5_000) }
        assertEquals(4, told.get())
        assertFailsWith<IllegalStateException> { b.run(Till.pay, Triple(1, 2, 1L)) }
        assertEquals(Accepted(0L), b.run(Till.moved, Unit))
    }

    @Test fun `virtual threads can wait and watch`() {
        val b = Ball(Till, store = object : Store by Store.None { override fun commit(changes: List<Change>, everything: () -> Sequence<Change>) = Thread.sleep(1) })
        val watches = (0 until 50).map { b.watch(Till.moved, Unit) {} }
        java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor().use { pool ->
            val all = (0 until 2_000).map { i -> pool.submit<Reply<Long>> { b.run(Till.pay, Triple(i % 10, 11, 1L)) } }
            assertEquals(1_000, all.count { it.get() is Accepted })
        }
        watches.forEach { it.close() }
        assertEquals(Accepted(1_200L), b.run(Till.two, 11 to 12))
    }

    @Test fun `a reader sees all changes of a step or none`() {
        val wide = object : Module("wide") {
            private val row = cell<Int, Int>("row", 0)
            private val fill = step<Pair<Int, Int>, Unit>("fill") { val c = set(row) { it.first }; decide { c to it.second } }
            val all = step<Int, Unit>("all") { val each = includeEach(fill) { n -> (0 until 200).map { it to n } }; decide { each() } }
            private val one = step<Int, Int>("one") { val c = read(row) { it }; decide { c.value } }
            val seen = step<Unit, Set<Int>>("seen") { val each = includeEach(one) { 0 until 200 }; decide { each().toSet() } }
            val listed = step<Unit, Set<Int>>("listed") { val c = readAll(row); decide { c.entries.map { it.second }.toSet() } }
        }
        val b = Ball(wide); b.run(wide.all, 1)
        val writer = thread { for (n in 2..3_000) b.run(wide.all, n) }
        while (writer.isAlive) for (s in listOf(wide.seen, wide.listed)) assertEquals(1, (b.run(s, Unit) as Accepted).value.size)
    }

    @Test fun `exactly one of many buyers gets the last item`() {
        repeat(50) {
            val b = Ball(Till); val won = java.util.concurrent.atomic.AtomicInteger()
            together(*Array(8) { i -> { if (b.run(Till.pay, Triple(50, i, 100L)) is Accepted) won.incrementAndGet() } })
            assertEquals(1, won.get())
        }
    }
}
