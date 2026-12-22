package bank.storage

import platform.Db

class DbStorage(private val db: Db, private val onFault: (String, Throwable) -> Unit) : Storage {
    override fun nextId() = db.nextId()
    override fun <R> transaction(work: () -> R) = db.transaction(work)
    override fun <R : Any> once(key: String?, input: Any, work: () -> R) = db.once(key, input, work)
    override fun attempt(work: () -> Unit) =
        try { db.savepoint(work) } catch (e: Exception) { onFault("listener", e) }

    override fun <K : Comparable<K>, V : Any> table(name: String, index: ((V) -> Any)?) = object : Table<K, V> {
        private val table = db.table<K, V>(name, index)
        override fun get(key: K) = table[key]
        override fun set(key: K, value: V) { table[key] = value }
        override fun add(key: K, n: Long) = table.add(key, n)
        override fun where(value: Any) = table.where(value)
        override fun lock(vararg keys: K, onlyAdd: Set<K>) = table.lock((onlyAdd + keys).sorted(), onlyAdd - keys.toSet())
    }
}
