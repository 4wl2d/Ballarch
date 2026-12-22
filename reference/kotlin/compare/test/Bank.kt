import ballarch.Change
import ballarch.Codec
import ballarch.FileStore
import ballarch.Store
import ballarch.Time
import java.io.DataInputStream
import java.io.File
import java.io.ObjectInputStream
import java.io.ObjectStreamClass
import java.lang.reflect.InvocationTargetException
import java.net.URLClassLoader
import java.nio.file.Path
import java.util.PriorityQueue
import java.util.concurrent.Callable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import shared.Env
import shared.Mailer
import shared.Request
import shared.Response

/** A compiled version of the program, such as `clean-3`: side, number of features, and the seeded mistake if there is one. */
class Version(val name: String) {
    val side = name.substringBefore('-')
    val features = name.split('-')[1].toInt()
    /** What a transfer costs on top of its amount. */
    val fee = if (features >= 6) 1L else 0L
    private val loader = URLClassLoader(arrayOf(File(all, name).toURI().toURL()), javaClass.classLoader)

    @Suppress("UNCHECKED_CAST")
    fun app(env: Env) = try {
        loader.loadClass("bank.MainKt").getMethod("app", Env::class.java).invoke(null, env) as (Request) -> Response
    } catch (e: InvocationTargetException) { throw e.targetException }
    override fun toString() = name

    /** A file store that finds the classes of this version. */
    fun store(file: Path) = FileStore(file, codec = object : Codec by Codec.Default {
        override fun read(from: DataInputStream): Any? {
            from.mark(1)
            if (from.readByte().toInt() != 4) return from.reset().let { Codec.Default.read(from) }
            return object : ObjectInputStream(from) { override fun resolveClass(d: ObjectStreamClass) = Class.forName(d.name, false, loader) }.readObject()
        }
    })

    companion object {
        private val all = File(System.getProperty("versions"))
        val correct = all.list()!!.filter { Regex("[a-z]+-\\d+") matches it || it == "lean-6-credit" }.sorted().map(::Version)
    }
}

/** A disk, a clock and an executor on one thread. The disk can fail just before or just after its [crashAt]-th write. */
class Disk(private val crashAt: Int = 0, private val afterWrite: Boolean = false) : Store, Time, Executor {
    private val cells = LinkedHashMap<Pair<String, Any>, Any>()
    private val ready = ArrayDeque<Runnable>()
    private val timers = PriorityQueue(compareBy<Triple<Long, Int, () -> Unit>>({ it.first }, { it.second }))
    private var clock = 1_796_083_200_000   // 2026-12-01
    private var writes = 0
    private var down = false
    var crashed = false
        private set

    override fun load(each: (Change) -> Unit) { down = false; ready.clear(); timers.clear(); cells.forEach { (k, v) -> each(Change(k.first, k.second, v)) } }
    override fun commit(changes: List<Change>, everything: () -> Sequence<Change>) {
        check(!down) { "the process is down" }
        val crash = ++writes == crashAt
        if (!crash || afterWrite) for (c in changes) c.value?.let { cells[c.cells to c.key] = it } ?: cells.remove(c.cells to c.key)
        if (crash) { crashed = true; down = true; error("crash") }
    }
    override fun now() = clock
    override fun after(millis: Long, run: () -> Unit) { timers += Triple(clock + millis, writes, run) }
    override fun execute(run: Runnable) { ready += run }

    /** Runs what is due in the next [millis]. */
    fun pass(millis: Long = 0) {
        val until = clock + millis
        while (!down) {
            val next = ready.removeFirstOrNull() ?: timers.peek()?.takeIf { it.first <= until }?.let { timers.poll(); clock = maxOf(clock, it.first); Runnable(it.third) } ?: break
            try { next.run() } catch (e: IllegalStateException) { if (!down) throw e }
        }
        clock = until
    }
}

/** A store whose writes take a millisecond, so that callers overlap. */
class SlowStore : Store {
    override fun load(each: (Change) -> Unit) {}
    override fun commit(changes: List<Change>, everything: () -> Sequence<Change>) = Thread.sleep(1)
}

/** One running program, driven only through its request handler. */
class Bank(private val version: Version, val disk: Disk = Disk(), private val mailer: Mailer = Mailer { _, _ -> true }, store: Store = disk) {
    val faults = CopyOnWriteArrayList<String>()
    private val report = { where: String, e: Throwable -> faults += "$where: $e" }
    private val env = if (store === disk) Env(disk, disk, disk, mailer, onFault = report) else Env(store, mailer = mailer, onFault = report)
    private var app = try { version.app(env) } catch (e: IllegalStateException) { if (disk.crashed) version.app(env) else throw e }

    fun restart() { app = version.app(env) }
    fun call(method: String, path: String, vararg body: Pair<String, Any>, key: String? = null) = app(Request(method, path, body.toMap(), key))
    fun get(path: String) = call("GET", path).body
    fun open(id: String, amount: Long) = call("POST", "/accounts/$id", "amount" to amount).status
    fun send(from: String, to: String, amount: Long, key: String? = null) = call("POST", "/transfers", "from" to from, "to" to to, "amount" to amount, key = key)
    fun balance(id: String) = get("/accounts/$id") as Long
    @Suppress("UNCHECKED_CAST")
    fun history(id: String) = (get("/accounts/$id/history") as List<Map<String, Any>>).map { it["other"] to it["amount"] as Long }
}

/** Runs [work] on [threads] threads that start together, and returns the results. */
fun <R> together(threads: Int, work: (Int) -> R): List<R> {
    val start = CyclicBarrier(threads)
    return Executors.newFixedThreadPool(threads).use { pool -> pool.invokeAll(List(threads) { Callable { start.await(); work(it) } }).map { it.get() } }
}
