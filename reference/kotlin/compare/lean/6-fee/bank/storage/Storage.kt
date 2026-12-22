package bank.storage

interface Storage {
    /** A table, with an [index] on a column if its rows are never changed. */
    fun <K : Comparable<K>, V : Any> table(name: String, index: ((V) -> Any)? = null): Table<K, V>
    fun nextId(): Long
    fun <R> transaction(work: () -> R): R

    /** A transaction that gives the same [key] its first answer again, and null if the [input] is another one. */
    fun <R : Any> once(key: String?, input: Any, work: () -> R): R?

    /** Runs a part of a transaction; if it fails, its changes are dropped and the fault is reported. */
    fun attempt(work: () -> Unit)
}

interface Table<K : Comparable<K>, V : Any> {
    operator fun get(key: K): V?
    operator fun set(key: K, value: V)

    /** The rows with this value in the column of the index, in the order of their keys. */
    fun where(value: Any): List<V>

    /** Adds to a number. Others may do so at the same time. */
    fun add(key: K, n: Long)

    /** Locks the rows until the transaction ends, [onlyAdd] for [add] alone. Call it before reading what the decision depends on. */
    fun lock(vararg keys: K, onlyAdd: Set<K> = emptySet())
}
