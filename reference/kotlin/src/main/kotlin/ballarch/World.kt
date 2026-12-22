package ballarch

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.PriorityQueue
import java.util.concurrent.Executor

/**
 * A deterministic world for tests: one thread, a clock that moves only in [settle], and a disk that survives a crash.
 * Every Ball made here runs each decision twice to catch impure ones, and writes a [trace] for the judge. What goes to the
 * disk passes through the [codec], as in a [FileStore]. The process ends at write [crashAt], before it or after it.
 */
class World(private val crashAt: Int = 0, private val crashAfterWrite: Boolean = false, private val codec: Codec = Codec.Default) : Store, Time, Executor {
    private class Crash : RuntimeException("crash")

    private val disk = LinkedHashMap<Pair<String, Any>, Any>()
    private val ready = ArrayDeque<Runnable>()
    private val timers = PriorityQueue(compareBy<Triple<Long, Int, () -> Unit>>({ it.first }, { it.second }))
    private var clock = 1_000_000L
    private var order = 0
    private var broken = false

    /** The lines of all Balls made here, for `ballarch.py judge`. */
    val trace = ArrayList<String>()
    /** What the Balls reported. */
    val faults = ArrayList<String>()
    /** The number of writes so far. */
    var commits = 0
        private set
    /** Whether write [crashAt] was reached. */
    var crashed = false
        private set

    /** Starts a Ball on what the disk holds. */
    fun ball(vararg modules: Module) =
        Ball(*modules, store = this, time = this, executor = this, trace = trace::add, runTwice = true, onFault = { where, e -> if (e !is Crash) faults += "$where: $e" })

    /**
     * Runs everything that is due, moving the clock from timer to timer, until nothing is left. To do something before a later
     * timer, give it to the clock first: `world.after(720_000) { ball.run(…) }`, then `settle()`.
     */
    fun settle() {
        while (!broken) (ready.removeFirstOrNull() ?: timers.poll()?.let { clock = maxOf(clock, it.first); Runnable(it.third) } ?: return).run()
    }

    /** Lets time go by while nothing runs, as when the machine is off. A negative number sets the clock back. */
    fun pass(millis: Long) { clock += millis }

    override fun now() = clock
    override fun after(millis: Long, run: () -> Unit) { timers += Triple(clock + millis, order++, run) }
    override fun execute(run: Runnable) { ready += run }
    /** A new process: only the disk is left of the old one. */
    override fun load(each: (Change) -> Unit) {
        broken = false; ready.clear(); timers.clear()
        disk.forEach { (k, v) -> each(Change(k.first, k.second, v)) }
    }

    override fun commit(changes: List<Change>, everything: () -> Sequence<Change>) {
        val crash = ++commits == crashAt
        if (!crash || crashAfterWrite) for (c in changes) (c.cells to written(c.key)).let { if (c.value == null) disk -= it else disk[it] = written(c.value) }
        if (crash) { crashed = true; broken = true; throw Crash() }
    }

    private fun written(v: Any): Any = ByteArrayOutputStream().let { b -> codec.write(v, DataOutputStream(b)); codec.read(DataInputStream(ByteArrayInputStream(b.toByteArray())))!! }

    companion object {
        /**
         * Runs [scenario] once without a crash, and once for a crash just before and just after each of its commits, and
         * [afterwards] after each run. Fails if a Ball reported a fault. Returns the number of runs.
         */
        fun everyCrash(scenario: (World) -> Unit, codec: Codec = Codec.Default, afterwards: (World) -> Unit): Int {
            var at = 0
            while (true) {
                for (after in listOf(false, true)) {
                    val w = World(at, after, codec)
                    try { scenario(w) } catch (e: Throwable) { if (!w.crashed) throw e }
                    if (at > 0 && !w.crashed) return 2 * at - 1
                    try { afterwards(w); check(w.faults.isEmpty()) { "faults: ${w.faults}" } } catch (e: Throwable) {
                        throw AssertionError("crash ${if (after) "after" else "before"} write $at: ${e.message}", e)
                    }
                    if (at == 0) break
                }
                at++
            }
        }
    }
}
