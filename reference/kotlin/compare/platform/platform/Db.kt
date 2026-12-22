package platform

import ballarch.Change
import ballarch.Store
import java.io.Serializable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.Lock
import java.util.concurrent.locks.LockSupport
import java.util.concurrent.locks.ReentrantLock
import java.util.concurrent.locks.ReentrantReadWriteLock

/**
 * Stands for the database and the transaction library that a Clean Architecture program has under it: typed tables,
 * transactions bound to the thread, row locks held until the commit is durable, increment locks, indexes, savepoints,
 * sequences, and answers kept per request key. It writes to the same [Store] as Ballarch, and transactions that are ready
 * at the same time share one write.
 */
class Db(private val store: Store, private val now: () -> Long, private val lockMillis: Long = 2_000) {
    private class Write(val row: Row, val value: Any?, val add: Boolean) {
        fun over(old: Any?) = if (add) (old as Long? ?: 0) + value as Long else value
    }

    private data class Row(val table: Table<*, *>, val key: Any)
    private data class Answer(val input: Any, val answer: Any, val until: Long) : Serializable

    private class Tx {
        val thread: Thread = Thread.currentThread()
        val writes = ArrayList<Write>()
        val locks = ArrayList<Lock>()
        val afterCommit = ArrayList<() -> Unit>()
        var fault: Throwable? = null
        @Volatile var done = false
    }

    /** The rows that an index has for one value, in the order of their keys. A reader sees all rows of one [insert] or none. */
    @Suppress("UNCHECKED_CAST")
    internal class Page {
        private val rows = ArrayList<Pair<Comparable<Any>, Any>>()
        fun insert(added: Iterable<Pair<Any, Any?>>) = synchronized(this) {
            for ((key, row) in added) (key as Comparable<Any>).let { k -> rows.add(rows.indexOfLast { it.first < k } + 1, k to row!!) }
        }
        fun read() = synchronized(this) { rows.map { it.second } }
    }

    @Suppress("UNCHECKED_CAST")
    inner class Table<K : Any, V : Any> internal constructor(val name: String) {
        internal val rows = ConcurrentHashMap<Any, Any>()
        private val locks = ConcurrentHashMap<K, ReentrantReadWriteLock>()
        private var column: ((V) -> Any)? = null
        private val pages = ConcurrentHashMap<Any, Page>()          // per value of the column

        /** The committed value, or what this transaction has made of it. */
        operator fun get(key: K): V? {
            var value = rows[key]
            current.get()?.writes?.let { for (w in it) if (w.row.table === this && w.row.key == key) value = w.over(value) }
            return value as V?
        }
        operator fun set(key: K, value: V?) { tx().writes += Write(Row(this, key), value, false) }

        /** `SET v = v + n`. Transactions that only add to a row do not wait for each other; in most databases they do. */
        fun add(key: K, n: Long) {
            hold(lockOf(key), shared = true)
            tx().writes += Write(Row(this, key), n, true)
        }

        /** `SELECT … FOR UPDATE`: waits for each row in the given order. The rows in [onlyAdd] are locked as [add] locks them. */
        fun lock(keys: Iterable<K>, onlyAdd: Set<K> = emptySet()) = keys.forEach { hold(lockOf(it), shared = it in onlyAdd) }
        private fun lockOf(key: K) = locks.computeIfAbsent(key) { ReentrantReadWriteLock() }

        /** `SELECT … WHERE column = ? ORDER BY key`, for a table with an index: the committed rows. */
        fun where(value: Any): List<V> = pages[value]?.read() as List<V>? ?: emptyList()
        fun all(): List<Pair<K, V>> = rows.map { it.key as K to it.value as V }

        internal fun page(row: Any?): Page? = column?.let { c -> row?.let { pages.computeIfAbsent(c(it as V)) { Page() } } }
        internal fun index(by: (V) -> Any) {
            column = by
            for (row in all().sortedBy { it.first as Comparable<Any> }) page(row.second)!!.insert(listOf(row))
        }
    }

    private val tables = ConcurrentHashMap<String, Table<*, *>>()
    private val current = ThreadLocal<Tx?>()
    private val ids = AtomicLong(1)
    private val open = AtomicInteger()                              // transactions that have not ended
    private val queue = ConcurrentLinkedQueue<Tx>()
    private val writer = ReentrantLock()
    private val turns = Array(1024) { ReentrantReadWriteLock() }    // one per request key; always taken before any row
    private val answers = table<String, Answer>("answers")
    private val oldest = ConcurrentLinkedQueue<Pair<String, Long>>()
    @Volatile private var stopped: Throwable? = null

    init {
        store.load { c ->
            val rows = table<Any, Any>(c.cells).rows
            c.value?.let { rows[c.key] = it } ?: rows.remove(c.key)
            (c.key as? Long)?.let { ids.accumulateAndGet(it + 1, ::maxOf) }
        }
        oldest += answers.all().map { it.first to it.second.until }.sortedBy { it.second }
    }

    /** A table, with an [index] on a column if its rows are never changed. */
    @Suppress("UNCHECKED_CAST")
    fun <K : Any, V : Any> table(name: String, index: ((V) -> Any)? = null) =
        (tables.computeIfAbsent(name) { Table<K, V>(it) } as Table<K, V>).also { if (index != null) it.index(index) }
    fun nextId() = ids.getAndIncrement()

    /** Runs [work] in the transaction of this thread, or in a new one that commits at the end and rolls back on an exception. */
    fun <R> transaction(work: () -> R): R {
        if (current.get() != null) return work()
        val tx = Tx()
        current.set(tx)
        open.incrementAndGet()
        val result = try { work().also { commit(tx) } } finally { open.decrementAndGet(); current.remove(); tx.locks.forEach { it.unlock() } }
        tx.afterCommit.forEach { it() }
        return result
    }

    /** Runs [work]; if it throws, only its own writes are lost. */
    fun savepoint(work: () -> Unit) {
        val tx = tx(); val writes = tx.writes.size; val after = tx.afterCommit.size
        try { work() } catch (e: Exception) {
            while (tx.writes.size > writes) tx.writes.removeLast()
            while (tx.afterCommit.size > after) tx.afterCommit.removeLast()
            throw e
        }
    }

    fun afterCommit(run: () -> Unit) { tx().afterCommit += run }

    /** A transaction whose answer is kept for a day: the same [key] gets it again, and null if the [input] differs. */
    @Suppress("UNCHECKED_CAST")
    fun <R : Any> once(key: String?, input: Any, work: () -> R): R? = transaction {
        if (key == null) return@transaction work()
        hold(turns[Math.floorMod(key.hashCode(), turns.size)])
        while ((oldest.peek()?.second ?: Long.MAX_VALUE) <= now()) oldest.poll()?.let { answers[it.first] = null }
        answers[key]?.let { return@transaction if (it.input == input) it.answer as R else null }
        work().also { val until = now() + 24 * 3_600_000; answers[key] = Answer(input, it, until); afterCommit { oldest += key to until } }
    }

    private fun tx() = checkNotNull(current.get()) { "no transaction" }

    private fun hold(row: ReentrantReadWriteLock, shared: Boolean = false) {
        if (row.isWriteLockedByCurrentThread || shared && row.readHoldCount > 0) return
        val lock = if (shared) row.readLock() else row.writeLock()
        check(lock.tryLock(lockMillis, MILLISECONDS)) { "deadlock: a row stayed locked for $lockMillis ms" }
        tx().locks += lock
    }

    /** Returns when the writes are durable and visible. Whoever finds the writer free writes for everybody who waits. */
    private fun commit(tx: Tx) {
        if (tx.writes.isEmpty()) return
        if (store === Store.None) return show(tx)
        queue += tx
        while (!tx.done) {
            if (writer.tryLock()) {
                try { if (!tx.done) write() } finally { writer.unlock() }
                queue.peek()?.let { LockSupport.unpark(it.thread) }
            } else LockSupport.park(this)
        }
        tx.fault?.let { throw IllegalStateException("the store failed; whether this transaction committed is unknown", it) }
    }

    private fun write() {
        val until = System.nanoTime() + 50_000                      // like commit_delay of PostgreSQL
        while (queue.size < open.get() && System.nanoTime() < until) Thread.onSpinWait()
        val batch = generateSequence { queue.poll() }.toList()
        val fault = stopped ?: try {
            val rows = LinkedHashMap<Row, Any?>()
            for (tx in batch) for (w in tx.writes) rows[w.row] = w.over(if (w.row in rows) rows[w.row] else w.row.table.rows[w.row.key])
            val changes = rows.map { (row, value) -> Change(row.table.name, row.key, value) }
            store.commit(changes) { tables.values.asSequence().flatMap { t -> t.rows.asSequence().map { Change(t.name, it.key, it.value) } } + changes }
            batch.forEach(::show)
            null
        } catch (e: Throwable) { stopped = e; e }
        for (tx in batch) { tx.fault = fault; tx.done = true; if (tx.thread !== Thread.currentThread()) LockSupport.unpark(tx.thread) }
    }

    /** Makes the writes of a transaction visible. */
    private fun show(tx: Tx) {
        for (w in tx.writes) w.row.table.rows.compute(w.row.key) { _, old -> w.over(old) }
        tx.writes.groupBy({ it.row.table.page(it.value) }, { it.row.key to it.value }).forEach { (page, rows) -> page?.insert(rows) }
    }
}
