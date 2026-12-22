package ballarch

import java.io.Serializable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.LockSupport
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Makes a run repeatable (rule B5): a second run with the same [key] by the same caller [by] gets the first answer. */
data class Once(val key: String, val by: String = "")

/** The Ball refused a step that makes calls, before it began. */
enum class Busy { TooManyOpenCalls }
/** The Ball refused a step because its [Once] belongs to an earlier run with another input. */
enum class Reused { KeyUsedWithAnotherInput }

/** The clock of a Ball. */
interface Time {
    /** Milliseconds since 1970. They have to go on while the program is down. */
    fun now(): Long
    /** Calls [run] once, after [millis] or earlier. The Ball looks at the clock again and waits for the rest. */
    fun after(millis: Long, run: () -> Unit)

    /** The clock of this computer. It waits for a minute at most, so that it notices when it was set forward or the computer slept. */
    class System internal constructor(private val longest: Long) : Time, AutoCloseable {
        constructor() : this(60_000)
        private val timer = Executors.newSingleThreadScheduledExecutor { Thread(it, "ballarch-time").apply { isDaemon = true } }
        override fun now() = java.lang.System.currentTimeMillis()
        override fun after(millis: Long, run: () -> Unit) { timer.schedule(run, minOf(millis, longest), TimeUnit.MILLISECONDS) }
        override fun close() { timer.shutdownNow() }
    }
}

/** The cells in which a Ball keeps its own state, next to the cells of the modules. */
internal object Kept : Module("ballarch") {
    val calls = cell<Long, CallRecord?>("calls", null)
    val once = cell<String, Answered?>("once", null)
    val ids = cell<String, Long>("ids", 0)
}

internal data class Answered(val input: Any?, val reply: Reply<Any?>, val until: Long) : Serializable

/**
 * Everything that one commit can change (rule B9), and the machine that runs steps over it.
 *
 * Callers on any thread hand their steps to whichever thread holds the lock. It runs all waiting steps in order,
 * commits them together, and then releases the replies: a batch is whatever has queued, and nobody waits to fill one.
 * Steps that only read run on the caller's thread, on a committed state.
 */
@Suppress("UNCHECKED_CAST")
class Ball(
    vararg modules: Module,
    /** Where durable cells are kept. */
    private val store: Store = Store.None,
    private val time: Time = Time.System(),
    /**
     * Runs ports and watchers. It must not run them on the calling thread, and it must take every task: one that it rejects
     * stops the Ball or loses a timer until the next start.
     */
    private val executor: Executor = Executors.newVirtualThreadPerTaskExecutor(),
    /** With this many open calls, a step that makes calls is refused before it begins. */
    private val maxOpenCalls: Int = 100_000,
    /** How long the answer to a [Once] is kept. */
    private val keepAnswersMillis: Long = 24 * 3_600_000L,
    /** Receives the lines described in `conformance/README.md`, from several threads. It must not call the Ball. */
    private val trace: ((String) -> Unit)? = null,
    /** Runs every decision twice and fails if the results differ (rule B3). For tests. */
    private val runTwice: Boolean = false,
    /** Hears about a failed reaction, follow-up or watcher, and about a store that failed. */
    private val onFault: (where: String, fault: Throwable) -> Unit = { where, fault -> System.err.println("ballarch: $where: $fault") },
) : AutoCloseable {
    /** What the modules declare; see [Manifest]. */
    val manifest = try { Manifest(modules.toList()) } catch (e: Throwable) { store.close(); throw e }

    private class Reader { @JvmField var busy = false }

    /** The cells of one kind that differ from the default or are in use, and their groups. */
    private class Kind { @JvmField val nodes = ConcurrentHashMap<Any, Node>(); @JvmField val groups = ConcurrentHashMap<Any, Group>() }

    private class Ticket(@JvmField val job: () -> Any?) {
        @JvmField val thread: Thread = Thread.currentThread()
        @JvmField var reply: Any? = null
        @JvmField var fault: Throwable? = null
        @JvmField @Volatile var done = false
        @JvmField @Volatile var parked = false
    }

    private val kinds: List<Cells<*, *>> = modules.flatMap { it.ownCells } + Kept.ownCells
    private val state = arrayOfNulls<Kind>(kinds.maxOf { it.index } + 1).also { for (k in kinds) it[k.index] = Kind() }
    private val calls = nodes(Kept.calls)
    private val lock = ReentrantLock()
    private val queue = ConcurrentLinkedQueue<Ticket>()
    private val batch = ArrayList<Ticket>()
    private val touched = ArrayList<Node>()
    private val changed = ArrayList<Node>()
    private val reader = ThreadLocal.withInitial { Reader() }
    private val lanes = HashMap<Any, ArrayDeque<Node>>()
    private val answers = ArrayDeque<Node>()
    @Volatile private var epoch = 0L
    @Volatile private var stopped: Throwable? = null
    private var ids = 0L
    private var idsKept = 0L
    private val laneOf = HashMap<Any, Pair<String, Any>>()
    private val inFlight: MutableSet<Long> = ConcurrentHashMap.newKeySet()
    private val silent = ConcurrentHashMap<Pair<String, Any>, Long>() // when the last attempt without an answer was sent, per lane
    private var restartedAt = 0L
    private val strangers = HashMap<Pair<String, Any>, Change>() // stored cells of modules that this Ball does not have
    private val lines = ArrayList<String>()
    @Volatile private var watching = false

    init {
        lock.lock() // calls that are started here may end before the last one has been started
        try { restore() } catch (e: Throwable) { store.close(); throw e } finally { leave() }
    }

    private fun restore() {
        val byName = kinds.associateBy { it.toString() }
        store.load { c ->
            val k = byName[c.cells]
            if (k == null) { if (c.value == null) strangers -= c.cells to c.key else strangers[c.cells to c.key] = c } else {
                val n = nodes(k)[c.key] ?: Node(k, c.key, k.default).also(::add)
                n.committed = c.value ?: k.default
                n.working = n.committed
                if (c.value == null) remove(n)
            }
        }
        ids = node(Kept.ids, "").committed as Long
        idsKept = ids
        if (ids > 0) restartedAt = time.now()
        answers += nodes(Kept.once).values.sortedBy { (it.committed as Answered).until }
        val open = calls.values.sortedBy { it.key as Long }
        for (n in open) (n.committed as CallRecord).let { manifest.step(it.then); if (it.port.isNotEmpty()) manifest.port(it.port) }
        trace?.invoke("""{"start":{"defaults":{${kinds.filter { it.module !== Kept }.joinToString(",") { "${quote(it)}:${json(it.default)}" }}},"cells":${cells()},"calls":${open.map { it.key }}},"time":${time.now()}}""")
        if (open.any { (it.committed as CallRecord).since > restartedAt }) { // the clock had stopped, and the targets may have forgotten all keys
            for (n in open) keep(n, (n.committed as CallRecord).copy(since = Long.MIN_VALUE))
            publish()
        }
        for (n in open) enqueue(n, restarted = true)
    }

    /** For the trace: the cells that differ from their default. */
    private fun cells() = kinds.filter { it.module !== Kept }.flatMap { nodes(it).values }.filter { it.committed != it.cells.default }.joinToString(",", "{", "}") { "${quote(it)}:${json(it.committed)}" }

    // ---- running steps -------------------------------------------------------------------------------------------

    /** Runs [step] and returns when its changes, its calls and its reply are committed. Throws what the step throws; then it has changed nothing. */
    fun <I, R> run(step: Step<I, R>, input: I, once: Once? = null): Reply<R> {
        val facts = known(step)
        require(step.role == Role.Plain) { "$step runs with its host only" }
        return (if (facts.onlyReads && once == null) read(facts, input) else submit { if (once == null) limited(facts, input) else answerOnce(facts, input, once) }) as Reply<R>
    }

    private fun known(step: Step<*, *>): Manifest.Facts = requireNotNull(manifest.factsOrNull(step)) { "$step is not a step of this Ball" }

    private fun outside() = check(!lock.isHeldByCurrentThread && !reader.get().busy) { "a step cannot use the Ball; include the other step" }

    private fun submit(job: () -> Any?): Any? {
        outside()
        val t = Ticket(job)
        queue += t
        val patience = System.nanoTime() + SPIN_NANOS
        while (!t.done) {
            if (!lock.isLocked && lock.tryLock()) lead(t)
            else if (System.nanoTime() < patience) Thread.onSpinWait()
            else {
                t.parked = true // whoever runs this step, or leaves the lock, from here on wakes this thread
                if (!t.done) if (lock.tryLock()) lead(t) else LockSupport.park(this)
                t.parked = false
            }
        }
        t.fault?.let { throw it }
        return t.reply
    }

    private fun lead(own: Ticket) { try { if (!own.done) runBatch() } finally { leave() } }

    /** Whoever had the lock wakes the next caller, who may have gone to sleep because it was taken. */
    private fun leave() {
        lock.unlock()
        queue.peek()?.let { if (it.parked) LockSupport.unpark(it.thread) }
    }

    private fun runBatch() {
        while (batch.size < MAX_BATCH) {
            val t = queue.poll() ?: break
            batch += t
            try { stopped?.let { throw IllegalStateException("the Ball has stopped", it) }; t.reply = t.job() } catch (e: Throwable) { t.fault = e }
        }
        try { publish() } catch (e: Throwable) {
            stopped = e
            for (t in batch) t.fault = IllegalStateException("the store failed; whether this step committed is unknown", e)
            fault("store", e)
        }
        for (t in batch) { t.done = true; if (t.parked) LockSupport.unpark(t.thread) }
        batch.clear()
    }

    /** A run that may be refused before it begins, unlike that of a follow-up. */
    private fun limited(facts: Manifest.Facts, input: Any?, key: String? = null): Reply<Any?> =
        if (facts.calls && calls.size >= maxOpenCalls) tooMany else attempt(facts, input, key)

    /** One run of a step with its time, its ids and its line in the trace. Without an [epoch] it runs under the lock. */
    private fun attempt(facts: Manifest.Facts, input: Any?, key: String? = null, epoch: Long = -1, reads: MutableSet<Node>? = null, certain: String? = null): Reply<Any?> {
        val f = Frame(this, time.now(), epoch, if (trace == null) null else Trace(facts.step, epoch, key), reads)
        f.certain = certain
        try {
            val said = decide(f, facts, input)
            if (runTwice) again(f, facts, input, said)
            f.still()
            f.trace?.let { say(epoch, it.end(said)) }
            return said
        } catch (e: Throwable) {
            f.still()
            f.rollback()
            f.trace?.let { say(epoch, it.fault(e)) }
            throw e
        } finally { if (f.issued > 0) ids += f.issued }
    }

    /** All of a step, or nothing of it. */
    private fun decide(f: Frame, facts: Manifest.Facts, input: Any?): Reply<Any?> =
        try { Accepted(runPart(f, open(f, facts, input))) } catch (e: Refusal) { f.rollback(); Refused(e.reason) }

    private fun again(first: Frame, facts: Manifest.Facts, input: Any?, said: Reply<Any?>) {
        fun changes(f: Frame) = generateSequence(f.undo) { it.before }.associate { it.node to it.node.working }
        val before = changes(first)
        first.rollback()
        val second = Frame(this, first.now, first.epoch, again = true)
        val same = decide(second, facts, input) == said && changes(second) == before
        if (!same) second.rollback()
        check(same) { "${facts.step} is not pure: two runs with the same input and cells differ" }
    }

    private fun say(epoch: Long, line: String) { if (epoch < 0) lines += line else trace!!(line) }

    /** The time, and a [line] with it in the trace. Several threads do this, and the times in a trace do not go back. */
    private fun stamp(line: (Long) -> String): Long = if (trace == null) time.now() else synchronized(lines) { time.now().also { trace(line(it)) } }

    /** Ids are kept in blocks, so that taking one does not write a cell each time. */
    internal fun id(n: Int): Long = (ids + n).also { if (it >= idsKept) { idsKept = it + (1 shl 20); keep(node(Kept.ids, ""), idsKept) } }

    private fun answerOnce(facts: Manifest.Facts, input: Any?, once: Once): Reply<Any?> {
        val now = time.now()
        while (answers.isNotEmpty() && (answers.first().working as Answered).until <= now) answers.removeFirst().let { n ->
            if (trace != null) (n.key as String).split(' ', limit = 2).let { (step, key) -> lines += """{"forget":[${quote(step)},${quote(key)}]}""" }
            keep(n, null)
        }
        val key = "${once.by.length} ${once.by} ${once.key}"
        val n = node(Kept.once, "${facts.step} $key")
        (n.working as Answered?)?.let {
            if (it.input != input) return Refused(Reused.KeyUsedWithAnotherInput)
            if (trace != null) lines += Trace(facts.step, key = key).end(it.reply)
            return it.reply
        }
        return limited(facts, input, key).also { if (it !== tooMany) { keep(n, Answered(input, it, now later keepAnswersMillis)); answers += n } }
    }

    // ---- inside one step ----------------------------------------------------------------------------------------

    private fun open(f: Frame, facts: Manifest.Facts, input: Any?): Part {
        val part = Part(facts, input, if (facts.guards.isEmpty()) emptyList() else facts.guards.map { open(f, it, input) })
        for (s in facts.step.slots) resolve(f, part, s)
        return part
    }

    /** Finds what a declared line stands for in this run: a cell, a group, or parts that are ready to run. */
    internal fun resolve(f: Frame, part: Part, s: Slot<Any?>) {
        val outer = f.part; val resolving = f.resolving; val sources = f.sources
        f.part = part; f.resolving = true; f.sources = null
        part.found[s.at] = when (s) {
            is Touch<Any?, *, *> -> s.keyOf(f, part.input).let { if (f.epoch < 0) node(s.cells, it) else peek(s.cells, it) }
            is Include<Any?, *, *> -> open(f, manifest.facts(s.step), s.input(f, part.input))
            is IncludeEach<Any?, *, *> -> s.inputs(f, part.input).toList().map { open(f, manifest.facts(s.step), it) }
            is ReadAll<Any?, *, *> -> s.group?.invoke(f, part.input)
            else -> null
        }
        if (f.sources != null || part.from != null) (part.from ?: arrayOfNulls<List<Source>>(part.found.size).also { part.from = it })[s.at] = f.sources
        f.part = outer; f.resolving = resolving; f.sources = sources
    }

    internal fun runPart(f: Frame, part: Part): Any? {
        for (g in part.guards) runPart(f, g)
        val step = part.facts.step; val outer = f.part
        f.part = part
        val reply = try {
            val said = step.body.let { if (it == null) Unit else it(f, part.input) }
            for (d in step.declared) f.change(d, part.input)
            f.failed?.let { throw it } // a decision cannot catch what ended a part of it
            said
        } catch (e: Throwable) { f.failed = e; throw e } finally { f.part = outer }
        for (r in part.facts.reactions) react(f, r, Reacted(part.input, reply))
        return reply
    }

    /** A reaction that fails takes back what it did, and leaves its host as if it had not run. */
    private fun react(f: Frame, facts: Manifest.Facts, input: Any?) {
        val mark = f.undo; val seen = f.trace?.mark(); val part = f.part; val resolving = f.resolving; val certain = f.certain
        f.certain = "a reaction"
        try { runPart(f, open(f, facts, input)) } catch (e: Throwable) {
            f.rollback(mark); f.trace?.back(seen!!); f.part = part; f.resolving = resolving; f.failed = null
            if (!f.again) fault("${facts.step}", e)
        } finally { f.certain = certain }
    }

    private fun nodes(cells: Cells<*, *>): ConcurrentHashMap<Any, Node> = state[cells.index]!!.nodes
    private fun groups(cells: Cells<*, *>): ConcurrentHashMap<Any, Group> = state[cells.index]!!.groups
    internal fun node(cells: Cells<*, *>, key: Any): Node = nodes(cells)[key] ?: Node(cells, key, cells.default).also { add(it); touched(it) }
    private fun peek(cells: Cells<*, *>, key: Any): Node = nodes(cells)[key] ?: Node(cells, key, cells.default)
    private fun add(n: Node) {
        val g = n.group() // first, because this may fail
        nodes(n.cells)[n.key] = n
        if (g != null) groups(n.cells).getOrPut(g, ::Group).add(n)
    }
    private fun remove(n: Node) {
        nodes(n.cells).remove(n.key)
        n.gone = true
        val g = n.group() ?: return
        val all = groups(n.cells); val old = all.getValue(g)
        old.gone++
        if (!old.mostlyGone()) return
        val left = old.all().filter { !it.gone }
        if (left.isEmpty()) all.remove(g) else all[g] = Group().also { left.forEach(it::add) }
    }
    private fun keep(n: Node, v: Any?) { n.working = v; touched(n) }
    internal fun touched(n: Node) { if (!n.touched) { n.touched = true; touched += n } }

    // ---- reading ------------------------------------------------------------------------------------------------

    private object Moved : RuntimeException(null, null, false, false) { private fun readResolve(): Any = Moved }

    internal fun stillAt(e: Long) { if (epoch != e) throw Moved }

    /** Runs on a committed state without a lock. If commits keep getting in between, the step queues like any other. */
    private fun read(facts: Manifest.Facts, input: Any?): Any? {
        outside()
        val r = reader.get()
        r.busy = true
        try {
            repeat(3) { val e = epoch; if (e and 1L == 0L) try { return attempt(facts, input, epoch = e) } catch (_: Moved) {} }
        } finally { r.busy = false }
        return submit { attempt(facts, input) }
    }

    internal fun all(f: Frame, cells: Cells<*, *>, group: Any?): List<Pair<Any, Any?>> {
        f.reads?.add(everyNode(cells))
        val list = ArrayList<Pair<Node, Any?>>()
        val from = if (group == null) nodes(cells).values else groups(cells)[group]?.all() ?: emptyList()
        for (n in from) { val v = if (f.epoch < 0) n.working else n.committed; if (v != cells.default && n.key !== Every) list += n to v }
        f.still()
        f.trace?.seeAll(if (group == null) "$cells" else "$cells[$group/", list)
        return list.map { it.first.key to it.second }
    }

    // ---- committing ---------------------------------------------------------------------------------------------

    /** Makes the batch durable, then visible, then lets its calls out. */
    private fun publish() {
        if (stopped != null || touched.isEmpty() && lines.isEmpty()) return
        for (n in touched) if (n.working !== n.committed && n.working != n.committed) changed += n
        if (trace != null) { lines.forEach(trace); lines.clear() }
        val opened = ArrayList<Node>(0); val closed = ArrayList<Node>(0); val woken = LinkedHashSet<Watch<*, *>>(0)
        if (changed.isNotEmpty()) {
            val durable = if (store === Store.None) emptyList() else changed.filter { it.cells.durable }.map(::change)
            if (durable.isNotEmpty()) store.commit(durable) {
                kinds.asSequence().filter { it.durable }.flatMap { nodes(it).values }.filter { it.working != it.cells.default }.map(::change) + strangers.values
            }
            stamp { """{"commit":${epoch / 2 + 1},"time":$it}""" }
            epoch++
            for (n in changed) {
                if (n.cells === Kept.calls) if (n.committed == null) opened += n else if ((n.working as CallRecord?).let { it == null || it.outcome != null }) closed += n
                if (watching) { woken += n.watches; nodes(n.cells)[Every]?.let { woken += it.watches } }
                n.committed = n.working
            }
            epoch++
            changed.clear()
        }
        for (n in touched) { n.touched = false; if (n.committed == n.cells.default && n.watches.isEmpty()) remove(n) }
        touched.clear()
        closed.forEach(::release)
        opened.forEach { enqueue(it, restarted = false) }
        woken.forEach { it.wake() }
    }

    private fun change(n: Node) = Change(n.cells.toString(), n.key, if (n.working == n.cells.default) null else n.working)

    // ---- calls --------------------------------------------------------------------------------------------------

    /** Calls with one target go out one at a time, in commit order. */
    private fun enqueue(n: Node, restarted: Boolean) {
        val c = n.committed as CallRecord
        val start = { start(n.key as Long, c, restarted) }
        if (c.to == null || c.outcome != null) return start()
        val lane = c.port to c.to
        laneOf[n.key] = lane
        val waiting = lanes.getOrPut(lane) { ArrayDeque() }
        waiting += n
        if (waiting.size == 1) start()
    }

    private fun release(n: Node) {
        val lane = laneOf.remove(n.key) ?: return
        val waiting = lanes.getValue(lane)
        val first = waiting.first() === n
        waiting.remove(n)
        if (waiting.isEmpty()) lanes.remove(lane) else if (first) waiting.first().let { start(it.key as Long, it.committed as CallRecord, false) }
    }

    /** Calls [what] now, or at a [moment] if the call is still open. The clock may be early, or it was set back while a timer ran. */
    private fun at(moment: Long, id: Long, what: () -> Unit) {
        if (calls[id] == null) return
        val left = moment - time.now()
        if (left <= 0) what() else time.after(left) { at(moment, id, what) }
    }

    private fun start(id: Long, c: CallRecord, restarted: Boolean) {
        if (c.outcome != null) return go { followUp(id, c, c.outcome) }
        if (c.port.isEmpty()) return at(c.until, id) { go { followUp(id, c, null) } }
        val port = manifest.port(c.port) as Port<Any?, Any?>
        // Without the record, because the clock may keep this for longer than the call is open.
        at(c.until, id) { if (id in inFlight) (calls[id]?.committed as CallRecord?)?.let { go { end(id, it, port, maybe = true) } } }
        // After a restart, a call that needs the mark was sent only if it has the mark. Any other may have been sent.
        val maybe = restarted && (c.sent || !needsMark(c, port))
        // The last attempt before a restart counts as sent at the restart, even if its call has ended.
        val free = if (c.to == null) 0 else maxOf(restartedAt, silent[c.port to c.to] ?: 0) later port.lingerMillis
        at(free, id) { go { send(id, c, port, attempt = 1, maybe) } }
    }

    /** A call that may never be repeated is marked before it leaves, so that a restart knows whether it has left. */
    private fun needsMark(c: CallRecord, port: Port<*, *>) = !port.repeatable(c, c.since)

    /** Makes one attempt, unless it is too late. [maybe] says that an earlier one got no answer, so it may have had its effect. */
    private fun send(id: Long, c: CallRecord, port: Port<Any?, Any?>, attempt: Int, maybe: Boolean) {
        fun late() = time.now().let { it >= c.until || maybe && !port.repeatable(c, it) }
        if (calls[id] == null) return
        if (late()) return end(id, c, port, maybe)
        if (needsMark(c, port)) submit { calls[id]?.let { n -> (n.working as CallRecord?)?.let { keep(n, it.copy(sent = true)) } } }
        val lane = if (c.to == null || port.lingerMillis == 0L) null else c.port to c.to
        var sent = time.now()
        val before = lane?.let { silent.put(it, sent) }
        inFlight += id
        val o = try {
            // Checked after the attempt is registered: if the deadline passed before, nobody else ends the call.
            if (late() || stopped != null) null else {
                sent = stamp { """{"send":$id,"attempt":$attempt,"time":$it}""" }
                if (lane != null) silent[lane] = sent
                port.send(Call(id, c.request, c.key, attempt, c.until - sent))
            }
        } catch (e: Throwable) { Unknown(e.toString()) } finally { inFlight -= id }
        // A final no covers the attempts before this one only if the target knew the key when this one arrived.
        val covered = !maybe || port.access == Access.Read || port.keyed(c, sent)
        if (lane != null) {
            val answered = o == null || o is Done || o is NotDone && (o.retry || covered)
            if (answered) if (before == null) silent.remove(lane, sent) else silent.replace(lane, sent, before)
            if (silent.size > 1000) silent.entries.removeIf { (l, at) -> at later manifest.port(l.first).lingerMillis <= time.now() }
        }
        fun again(maybe: Boolean) =
            at(minOf(c.until, time.now() later (50L shl minOf(attempt, 10))), id) { go { send(id, c, port, attempt + 1, maybe) } }
        when {
            o == null -> end(id, c, port, maybe)
            o is NotDone && o.retry -> { trace?.invoke("""{"not":$id}"""); again(maybe) }
            o is NotDone && !covered -> end(id, c, port, maybe = true)
            o is Unknown && port.repeatable(c, time.now()) -> again(maybe = true)
            o is Unknown -> end(id, c, port, maybe = true, o)
            else -> followUp(id, c, o)
        }
    }

    /** No more attempts: ask the target if it can tell, and otherwise report honestly. */
    private fun end(id: Long, c: CallRecord, port: Port<Any?, Any?>, maybe: Boolean, last: Outcome<Any?> = Unknown("no answer in time")) {
        if (calls[id] == null || stopped != null) return
        val o = when {
            !maybe -> NotDone("no success in time")
            port.access == Access.Read -> NotDone("no answer in time")
            else -> try { port.lookup?.invoke(Call(id, c.request, c.key, 0, 0)) ?: last } catch (_: Throwable) { last }
        }
        followUp(id, c, o)
    }

    /** Runs the follow-up and closes the call in one commit. If the follow-up fails, the outcome is kept and it runs again at the next start. */
    private fun followUp(id: Long, c: CallRecord, outcome: Outcome<Any?>?) {
        val step = manifest.facts(manifest.step(c.then))
        submit {
            val n = calls[id]
            val open = n?.working as CallRecord?
            if (n != null && open != null && (open.outcome == null || open.outcome == outcome)) {
                if (trace != null) lines += """{"end":$id,"outcome":${quote(outcome?.javaClass?.simpleName ?: "Time")}}"""
                try {
                    attempt(step, if (outcome == null) c.about else Answer(c.about, outcome), certain = "a follow-up")
                    keep(n, null)
                } catch (e: Throwable) {
                    keep(n, c.copy(outcome = outcome, sent = true))
                    fault(c.then, e)
                }
            }
        }
    }

    internal fun go(run: () -> Unit) = executor.execute { try { run() } catch (e: Throwable) { if (stopped == null) fault("machine", e) } }
    private fun fault(where: String, e: Throwable) { try { onFault(where, e) } catch (_: Throwable) {} }

    // ---- watching -----------------------------------------------------------------------------------------------

    private fun everyNode(cells: Cells<*, *>) = nodes(cells).getOrPut(Every) { Node(cells, Every, cells.default) }

    /**
     * Calls [show] with the reply of a reading step now and whenever it changes, until the result is closed. Quick successive
     * changes may be skipped, the last one never.
     */
    fun <I, R> watch(step: Step<I, R>, input: I, show: (Reply<R>) -> Unit): AutoCloseable {
        require(known(step).onlyReads) { "$step changes cells; only a step that reads can be watched" }
        val w = Watch<I, R>(this, step, input, show)
        try { w.refresh() } catch (e: Throwable) { w.close(); throw e }
        return w
    }

    internal fun <I, R> observe(w: Watch<I, R>): Reply<R> = submit {
        watching = true
        val reads = LinkedHashSet<Node>()
        try { attempt(manifest.facts(w.step), w.input, reads = reads) } finally {
            for (n in w.on - reads) { n.watches -= w; touched(n) }
            for (n in reads - w.on) n.watches += w
            w.on = reads
        }
    } as Reply<R>

    internal fun unwatch(w: Watch<*, *>) {
        if (stopped == null) submit { for (n in w.on) { n.watches -= w; touched(n) }; w.on = emptySet() }
    }

    /**
     * Stops taking steps, and closes the store and the clock. Open calls continue at the next start. An attempt that has begun
     * is not stopped. A step that only reads still sees the last commit.
     */
    override fun close() {
        outside()
        lock.lock()
        try { if (stopped == null) { stopped = IllegalStateException("it was closed"); trace?.invoke("""{"cells":${cells()}}""") } } finally {
            leave()
            (time as? AutoCloseable)?.close()
            store.close()
        }
    }

    internal object Every
    private companion object {
        const val MAX_BATCH = 4096
        val tooMany = Refused(Busy.TooManyOpenCalls)

        /** How long a waiting caller stays awake. Waking a thread costs more than most steps. */
        val SPIN_NANOS = if (Runtime.getRuntime().availableProcessors() > 1) 50_000L else 0L
    }
}

internal class Watch<I, R>(private val ball: Ball, val step: Step<I, R>, val input: I, private val show: (Reply<R>) -> Unit) : AutoCloseable {
    var on: Set<Node> = emptySet()
    private val one = ReentrantLock() // and not a monitor, which would hold on to the carrier of a virtual thread
    private val waiting = AtomicBoolean()
    private var shown: Reply<R>? = null
    private var closed = false

    fun wake() { if (waiting.compareAndSet(false, true)) ball.go(::refresh) }

    fun refresh(): Unit = one.withLock {
        waiting.set(false)
        if (!closed) ball.observe(this).let { if (it != shown) { shown = it; show(it) } }
    }

    override fun close(): Unit = one.withLock { closed = true; ball.unwatch(this) }
}
