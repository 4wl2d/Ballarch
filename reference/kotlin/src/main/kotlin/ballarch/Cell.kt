package ballarch

import kotlin.reflect.KType
import kotlin.reflect.typeOf

/** How a step touches a cell (rule B2), or what a request does to a target outside. */
enum class Access(internal val sees: Boolean, internal val changes: Boolean) {
    /** Sees the value. */ Read(true, false),
    /** Gives it a value, without seeing the old one. */ Set(false, true),
    /** Combines a value into it by an operator, without seeing it. */ Merge(false, true),
    /** Sees it and changes it. */ Update(true, true);

    /** How this access and a [later] one to the same cell by another step constrain the machine (rule B4). */
    internal fun before(later: Access): Relation = when {
        changes && later.sees -> Relation.Wait
        this == later && (this == Read || this == Merge) -> Relation.Free
        else -> Relation.Order
    }
}

internal enum class Relation {
    /** Any order gives the same result. */ Free,
    /** The changes must take effect in order, but nobody waits: the later step does not see what the earlier one does. */ Order,
    /** The later step sees what the earlier one changes, so it cannot decide before. */ Wait,
}

/**
 * The one operator that `merge` uses on a cell. It must be exact, and the order of two merges must not matter:
 * `op(op(v, a), b) == op(op(v, b), a)`. [repeats] says that merging a value twice equals merging it once.
 */
class Merge<V>(val name: String, val repeats: Boolean, val op: (V, V) -> V) {
    companion object {
        /** Wraps on overflow, as `Int` does. */
        val Sum: Merge<Int> = Merge("+", false, Int::plus)
        /** Wraps on overflow, as `Long` does. */
        val LongSum: Merge<Long> = Merge("+", false, Long::plus)
        /** Keeps the largest value. */
        fun <V : Comparable<V>> max(): Merge<V> = Merge("max", true) { a, b -> if (a >= b) a else b }
        /** Keeps the smallest value. */
        fun <V : Comparable<V>> min(): Merge<V> = Merge("min", true) { a, b -> if (a <= b) a else b }
        /** Keeps everything that was ever merged. */
        fun <T> union(): Merge<Set<T>> = Merge("union", true) { a, b -> a + b }
    }
}

/** A kind of cell: one cell per key, private to its module. Keys and values are immutable and have `equals`. */
open class Cells<K : Any, V> @PublishedApi internal constructor(
    internal val module: Module,
    internal val name: String,
    internal val default: V,
    internal val durable: Boolean,
    internal val types: List<KType>,
    internal val group: ((K) -> Any)? = null,
) {
    internal val index = synchronized(Cells) { next++ }
    internal open val merge: Merge<V>? get() = null

    private val full = "$module.$name"
    override fun toString(): String = full

    internal companion object { var next = 0 }
}

/** A kind of cell that has a merge operator, so steps may touch it with `merge`. */
class MergeCells<K : Any, V> @PublishedApi internal constructor(
    module: Module, name: String, default: V, durable: Boolean, types: List<KType>, override val merge: Merge<V>, group: ((K) -> Any)? = null,
) : Cells<K, V>(module, name, default, durable, types, group)

/**
 * Owns cells and the steps over them (rule B7). Keep cells `private`; other modules reach them by including, guarding
 * or reacting to the steps that the module exposes.
 */
abstract class Module(internal val moduleName: String) {
    override fun toString(): String = moduleName

    internal val ownSteps = ArrayList<Step<*, *>>()
    @PublishedApi internal val ownCells = ArrayList<Cells<*, *>>()

    /**
     * Declares a kind of cell. A [durable] one is written to the store. With [group], a step can read all cells of one group,
     * such as all orders of a customer.
     */
    protected inline fun <reified K : Any, reified V> cell(name: String, default: V, durable: Boolean = true, noinline group: ((K) -> Any)? = null): Cells<K, V> =
        Cells(this, name, default, durable, listOf(typeOf<K>(), typeOf<V>()), group).also { ownCells += it }

    /** Declares a kind of cell that steps may change with [merge]. The rest is as for the other kinds. */
    protected inline fun <reified K : Any, reified V> cell(name: String, default: V, merge: Merge<V>, durable: Boolean = true, noinline group: ((K) -> Any)? = null): MergeCells<K, V> =
        MergeCells<K, V>(this, name, default, durable, listOf(typeOf<K>(), typeOf<V>()), merge, group).also { ownCells += it }

    /** Declares a step: first what it touches, then what it decides. */
    protected inline fun <reified I, reified R> step(name: String, noinline plan: Plan<I, R>.() -> Unit): Step<I, R> = declare(name, listOf(typeOf<I>(), typeOf<R>()), plan)

    @PublishedApi internal fun <I, R> declare(name: String, types: List<KType>, plan: Plan<I, R>.() -> Unit): Step<I, R> =
        Step<I, R>(this, name, Role.Plain, null, types).also { Plan(it).plan(); ownSteps += it }

    /** A step that replies the value of one cell. */
    protected inline fun <reified K : Any, reified V> query(name: String, cells: Cells<K, V>): Step<K, V> = step(name) { val cell = read(cells) { it }; decide { cell.value } }

    /** Runs before every run of [host]. It may only see and refuse (rule B8). */
    protected fun <I> guard(host: Step<I, *>, plan: Plan<I, Unit>.() -> Unit) {
        ownSteps += Step<I, Unit>(this, "guard:$host", Role.Guard, host, unit).also { Plan(it).plan() }
    }

    /** Runs after every accepted run of [host], in the same commit. It cannot refuse, and changes only this module's cells (rule B8). */
    protected fun <I, R> react(host: Step<I, R>, plan: Plan<Reacted<I, R>, Unit>.() -> Unit) {
        ownSteps += Step<Reacted<I, R>, Unit>(this, "react:$host", Role.Reaction, host, unit).also { Plan(it).plan() }
    }
}

private val unit = listOf(typeOf<Any?>(), typeOf<Unit>())

/** What a reaction receives: the input and the reply of the step it reacts to. */
data class Reacted<out I, out R>(val input: I, val reply: R) : java.io.Serializable
