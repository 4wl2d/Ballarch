package bank.storage

interface Storage {
    /** A table, with an [index] on a column if its rows are never changed. */
    fun <K : Comparable<K>, V : Any> table(name: String, index: ((V) -> Any)? = null): Table<K, V>
    fun nextId(): Long
    fun <R> transaction(work: () -> R): R

    /** A transaction that gives the same [key] its first answer again, and null if the [input] is another one. */
    fun <R : Any> once(key: String?, input: Any, work: () -> R): R?
}

interface Table<K : Comparable<K>, V : Any> {
    operator fun get(key: K): V?
    operator fun set(key: K, value: V)

    /** The rows with this value in the column of the index, in the order of their keys. */
    fun where(value: Any): List<V>

    /** Locks the rows until the transaction ends. Call it before reading what the decision depends on. */
    fun lock(vararg keys: K)
}
