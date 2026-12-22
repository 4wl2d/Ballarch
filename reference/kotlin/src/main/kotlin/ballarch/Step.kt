package ballarch

import java.io.Serializable
import kotlin.reflect.KType

internal enum class Role { Plain, Guard, Reaction }

/** The answer to a run of a step. */
sealed interface Reply<out R>

/** The step did what it declares, and [value] is its reply. */
data class Accepted<out R>(val value: R) : Reply<R>, Serializable

/** The step changed nothing. */
data class Refused(val reason: Any?) : Reply<Nothing>, Serializable

/** A pure decision with a declared footprint. Create it with [Module.step]. */
class Step<I, R> internal constructor(internal val module: Module, internal val name: String, internal val role: Role, internal val host: Step<*, *>?, internal val types: List<KType>) {
    internal val slots = ArrayList<Slot<I>>()
    internal var body: (Frame.(I) -> R)? = null
    internal val declared = ArrayList<Declared<I>>()

    private val full = "$module.$name"
    override fun toString(): String = full
}

/** A change that is declared with its operand, and so needs no decision. */
internal class Declared<I>(val slot: Touch<I, *, *>, val operand: Inputs.(I) -> Any?)

/** What the key and the value of a declared change may use besides the input. Both are inputs too, and neither comes from a cell. */
sealed interface Inputs {
    /** The time of this run, in milliseconds. A test may choose it, and a repeat sees the same one. */
    val now: Long
    /** A number that this Ball never gives twice. */
    fun newId(): Long
}

/** One declared line of a footprint. The functions of [Plan] make them, and [Frame] says what a decision can do with each. */
sealed class Slot<I>(internal val at: Int)

/** A line that names one cell. */
sealed class Touch<I, K : Any, V>(at: Int, internal val cells: Cells<K, V>, internal val access: Access, internal val keyOf: Frame.(I) -> K) : Slot<I>(at)
class Read<I, K : Any, V> internal constructor(at: Int, c: Cells<K, V>, k: Frame.(I) -> K) : Touch<I, K, V>(at, c, Access.Read, k)
class Put<I, K : Any, V> internal constructor(at: Int, c: Cells<K, V>, k: Frame.(I) -> K) : Touch<I, K, V>(at, c, Access.Set, k)
class Blend<I, K : Any, V> internal constructor(at: Int, c: MergeCells<K, V>, k: Frame.(I) -> K) : Touch<I, K, V>(at, c, Access.Merge, k)
class Update<I, K : Any, V> internal constructor(at: Int, c: Cells<K, V>, k: Frame.(I) -> K) : Touch<I, K, V>(at, c, Access.Update, k)
class ReadAll<I, K : Any, V> internal constructor(at: Int, internal val cells: Cells<K, V>, internal val group: (Frame.(I) -> Any)?) : Slot<I>(at)
class Include<I, J, S> internal constructor(at: Int, internal val step: Step<J, S>, internal val input: Frame.(I) -> J) : Slot<I>(at)
class IncludeEach<I, J, S> internal constructor(at: Int, internal val step: Step<J, S>, internal val inputs: Frame.(I) -> Iterable<J>) : Slot<I>(at)
class Calls<I, Q, A, T> internal constructor(at: Int, internal val port: Port<Q, A>, private val next: () -> Step<Answer<T, A>, *>) : Slot<I>(at) { internal val then: Step<Answer<T, A>, *> get() = next() }
class Later<I, T> internal constructor(at: Int, private val next: () -> Step<T, *>) : Slot<I>(at) { internal val then: Step<T, *> get() = next() }

/** Declares the footprint of a step. A key comes from the input or from a cell declared above it. */
class Plan<I, R> internal constructor(private val step: Step<I, R>) {
    private fun <S : Slot<I>> S.also(): S = apply { step.slots += this }
    private val at get() = step.slots.size

    /** Sees one cell. */
    fun <K : Any, V> read(cells: Cells<K, V>, key: Frame.(I) -> K): Read<I, K, V> = Read(at, cells, key).also()
    /** Gives one cell a value without seeing the old one. */
    fun <K : Any, V> set(cells: Cells<K, V>, key: Frame.(I) -> K): Put<I, K, V> = Put(at, cells, key).also()
    /** Combines a value into one cell without seeing it. */
    fun <K : Any, V> merge(cells: MergeCells<K, V>, key: Frame.(I) -> K): Blend<I, K, V> = Blend(at, cells, key).also()
    /** Sees one cell and changes it. */
    fun <K : Any, V> update(cells: Cells<K, V>, key: Frame.(I) -> K): Update<I, K, V> = Update(at, cells, key).also()
    /** Sees every cell of a kind, or of one [group] of it, whose value is not the default. */
    fun <K : Any, V> readAll(cells: Cells<K, V>, group: (Frame.(I) -> Any)? = null): ReadAll<I, K, V> {
        require(group == null || cells.group != null) { "$cells has no group; declare it with the cell" }
        return ReadAll(at, cells, group).also()
    }

    /**
     * Sets a value in every accepted run, after the decision. Neither the key nor the value can come from a cell, and the
     * manifest says so. A step in which every change is declared like this needs no [decide].
     */
    fun <K : Any, V> set(cells: Cells<K, V>, key: Inputs.(I) -> K, value: Inputs.(I) -> V) { step.declared += Declared(set(cells, key), value) }
    /** The same for a merge. */
    fun <K : Any, V> merge(cells: MergeCells<K, V>, key: Inputs.(I) -> K, operand: Inputs.(I) -> V) { step.declared += Declared(merge(cells, key), operand) }

    /** Makes [step] of another module, or of this one, a part of this step: both commit or neither does. */
    fun <J, S> include(step: Step<J, S>, input: Frame.(I) -> J): Include<I, J, S> = Include(at, step, input).also()
    /** The same for any number of inputs. */
    fun <J, S> includeEach(step: Step<J, S>, inputs: Frame.(I) -> Iterable<J>): IncludeEach<I, J, S> = IncludeEach(at, step, inputs).also()

    /** Allows calls on [port]; the outcome of each arrives as the input of [then]. The block is for a step that is declared further down. */
    fun <Q, A, T> calls(port: Port<Q, A>, then: () -> Step<Answer<T, A>, *>): Calls<I, Q, A, T> = Calls<I, Q, A, T>(at, port, then).also()
    /** The same for a step that is declared further up. */
    fun <Q, A, T> calls(port: Port<Q, A>, then: Step<Answer<T, A>, *>): Calls<I, Q, A, T> = calls(port) { then }

    /** Allows running [then] later, once, with an input chosen now. */
    fun <T> later(then: () -> Step<T, *>): Later<I, T> = Later<I, T>(at, then).also()
    /** The same for a step that is declared further up. */
    fun <T> later(then: Step<T, *>): Later<I, T> = later { then }

    /** The decision. It may run more than once, so it depends on nothing but its input and what the [Frame] offers. */
    fun decide(body: Frame.(I) -> R) { step.body = body }
}

/** One run of a step: what its decision may do with the declared footprint. */
@Suppress("UNCHECKED_CAST")
class Frame internal constructor(
    private val ball: Ball,
    override val now: Long,
    internal val epoch: Long, // of the state that a step reads without the lock, or -1
    internal val trace: Trace? = null,
    internal val reads: MutableSet<Node>? = null,
    internal val again: Boolean = false, // the same run a second time
) : Inputs {
    internal var part: Part? = null
    internal var resolving = false // a key or an input, which may come from cells but changes nothing
    internal var sources: ArrayList<Source>? = null // of the key that is being computed
    internal var certain: String? = null // what is running, if it cannot be refused
    internal var failed: Throwable? = null
    internal var undo: Undo? = null
    internal var issued = 0

    override fun newId(): Long {
        check(epoch < 0) { "a step that only reads gets no ids" }
        return ball.id(issued++)
    }

    /** Ends the step: nothing it did takes effect. */
    fun refuse(reason: Any?): Nothing = throw (certain?.let { IllegalStateException("$it cannot refuse: $reason") } ?: Refusal(reason)).also { failed = it }

    /** What a declared line stands for. If the step has changed a value that this came from, it is resolved again. */
    private fun <T> at(s: Slot<*>): T {
        val p = part
        check(p != null && p.facts.step.slots.getOrNull(s.at) === s) { "a step may use only what it declares itself" }
        if (p.from?.get(s.at)?.any { it.node.working != it.value } == true) ball.resolve(this, p, s)
        if (resolving) p.from?.get(s.at)?.let(::cameFrom)
        return p.found[s.at] as T
    }

    private fun cameFrom(more: List<Source>) { sources = (sources ?: ArrayList()).also { it += more } }

    /** All that a reader sees has to come from one state, so a commit in between ends its attempt. */
    internal fun still() { if (epoch >= 0) ball.stillAt(epoch) }

    private fun see(t: Touch<*, *, *>): Any? {
        val n = at<Node>(t)
        val v = if (epoch < 0) n.working else n.committed
        still()
        reads?.add(n)
        if (resolving && epoch < 0) cameFrom(listOf(Source(n, v)))
        trace?.see(n, v)
        return v
    }

    private fun put(n: Node, v: Any?) {
        check(!resolving && epoch < 0) { "a key or an input may only read" }
        undo = Undo(n, n.working, undo)
        n.working = v
        ball.touched(n)
    }

    /** Takes back everything since [mark]. */
    internal fun rollback(mark: Undo? = null) {
        while (undo !== mark) undo = undo!!.let { it.node.working = it.old; it.before }
    }

    private fun change(t: Touch<*, *, *>, v: Any?) {
        val n = at<Node>(t)
        val op = if (t.access == Access.Merge) t.cells.merge as Merge<Any?> else null
        trace?.did(n, op?.name ?: "set", v)
        put(n, if (op == null) v else op.op(n.working, v))
    }

    internal fun change(d: Declared<Any?>, input: Any?) = change(d.slot, d.operand(this, input))

    /** The key of a declared cell, for example one made with [newId]. */
    val <K : Any> Touch<*, K, *>.key: K get() = at<Node>(this).key as K
    /** The value of the cell. */
    val <V> Read<*, *, V>.value: V get() = see(this) as V
    /** The value of the cell, with what this step has already done to it. */
    var <V> Update<*, *, V>.value: V
        get() = see(this) as V
        set(v) = change(this, v)
    /** Gives the cell the value [v]. */
    infix fun <V> Put<*, *, V>.to(v: V) = change(this, v)
    /** Merges [d] into the cell by the operator of its kind, whatever that is. */
    operator fun <V> Blend<*, *, V>.plusAssign(d: V) = change(this, d)

    /** The keys and values that differ from the default, in no particular order. */
    val <K : Any, V> ReadAll<*, K, V>.entries: Sequence<Pair<K, V>>
        get() {
            check(!resolving) { "a key or an input may not come from readAll" }
            return ball.all(this@Frame, cells, at(this)).asSequence() as Sequence<Pair<K, V>>
        }

    /** Runs the included step here and returns its reply. If it refuses or fails, so does the whole step. */
    operator fun <S> Include<*, *, S>.invoke(): S = ball.runPart(this@Frame, at(this)) as S
    /** Runs the included step for each input, in order. */
    operator fun <S> IncludeEach<*, *, S>.invoke(): List<S> = at<List<Part>>(this).map { ball.runPart(this@Frame, it) as S }

    /**
     * Calls the port after this step commits. [about] comes back with the outcome. [to] names what the request changes, such
     * as one valve, and calls with one [to] leave one at a time, in commit order. Without it, a call that sets something
     * shares its target with the others of the port, and any other call has a target of its own. [key] names the effect:
     * repeat the key to repeat the effect at most once.
     */
    fun <Q, T> Calls<*, Q, *, T>.call(request: Q, about: T, key: String? = null, to: Any? = null, withinMillis: Long = port.withinMillis) {
        val target = to ?: if (port.access == Access.Set) "" else null
        open(this, CallRecord(port.name, then.toString(), request, about, key, target, now, now later withinMillis), port)
    }

    /** Runs the declared step once, [afterMillis] after this step commits. */
    operator fun <T> Later<*, T>.invoke(input: T, afterMillis: Long = 0) {
        open(this, CallRecord("", then.toString(), null, input, null, null, now, now later afterMillis), null)
    }

    private fun open(s: Slot<*>, c: CallRecord, port: Port<*, *>?) {
        at<Any?>(s)
        val id = newId()
        trace?.call(id, c, port)
        put(ball.node(Kept.calls, id), c)
    }
}

internal class Refusal(val reason: Any?) : RuntimeException(null, null, false, false)

/** A step with its input, and for each line of its footprint the cell, group or parts that it stands for, and what this came from. */
internal class Part(val facts: Manifest.Facts, val input: Any?, val guards: List<Part>) {
    val found = arrayOfNulls<Any>(facts.step.slots.size)
    var from: Array<List<Source>?>? = null
}

/** A value that a key, a group or an input was computed from. */
internal class Source(val node: Node, val value: Any?)

/** A change of a running step, with the value and the change before it. */
internal class Undo(val node: Node, val old: Any?, val before: Undo?)

internal class Node(@JvmField val cells: Cells<*, *>, @JvmField val key: Any, value: Any?) {
    @JvmField @Volatile var committed: Any? = value
    @JvmField var working: Any? = value
    @JvmField var touched = false
    @JvmField var gone = false // the Ball has forgotten it, because it had the default
    @JvmField var watches: Set<Watch<*, *>> = emptySet()

    @Suppress("UNCHECKED_CAST")
    internal fun group(): Any? = if (key === Ball.Every) null else (cells.group as ((Any) -> Any)?)?.invoke(key)
    override fun toString() = group().let { if (it == null) "$cells[$key]" else "$cells[$it/$key]" }
}

/**
 * The cells of one group, for a reader without the lock while a step adds cells. The array only grows, so whoever takes it
 * has all cells of the last commit. A cell that is gone stays, and since it has the default, no reader takes it for a
 * member. When most are gone, the Ball makes a new group; who still reads the old one finds that a commit has overtaken it.
 */
internal class Group {
    @Volatile private var nodes = arrayOfNulls<Node>(4)
    @Volatile private var size = 0 // written last and read first, so that a reader sees every node it takes in full
    @JvmField var gone = 0

    fun add(n: Node) {
        val end = size
        if (end == nodes.size) nodes = nodes.copyOf(2 * end)
        nodes[end] = n
        size = end + 1
    }

    @Suppress("UNCHECKED_CAST")
    fun all(): List<Node> { val end = size; return nodes.asList().subList(0, end) as List<Node> }
    fun mostlyGone() = 2 * gone > size
}
