package bank.storage

import platform.Db

class DbStorage(private val db: Db) : Storage {
    override fun nextId() = db.nextId()
    override fun <R> transaction(work: () -> R) = db.transaction(work)
    override fun <R : Any> once(key: String?, input: Any, work: () -> R) = db.once(key, input, work)

    override fun <K : Comparable<K>, V : Any> table(name: String, index: ((V) -> Any)?) = object : Table<K, V> {
        private val table = db.table<K, V>(name, index)
        override fun get(key: K) = table[key]
        override fun set(key: K, value: V) { table[key] = value }
        override fun where(value: Any) = table.where(value)
        override fun lock(vararg keys: K) = table.lock(keys.sorted())
    }
}
