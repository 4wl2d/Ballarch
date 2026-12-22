package platform

import ballarch.Time
import java.io.Serializable
import java.util.concurrent.Executor

enum class Delivery { SENT, REJECTED, UNKNOWN }

/**
 * A transactional outbox with its relay, as a library offers it. A message is a row that commits with the transaction that
 * puts it, and leaves after that commit. Without an answer it is sent again with the same key, also after a restart, for
 * [keepMillis], the time for which the target remembers keys; then the delivery is `UNKNOWN`. [finished] runs in the
 * transaction that removes the row.
 */
class Outbox<M : Serializable>(
    name: String, private val db: Db, private val time: Time, private val executor: Executor, private val keepMillis: Long,
    private val send: (message: M, key: String) -> Boolean, private val finished: (key: String, Delivery) -> Unit,
) {
    private data class Waiting(val message: Any, val since: Long) : Serializable
    private val rows = db.table<String, Waiting>(name)

    init { for ((key, row) in rows.all()) relay(key, row, 1) }

    fun put(key: String, message: M) {
        val row = Waiting(message, time.now())
        rows[key] = row
        db.afterCommit { relay(key, row, 1) }
    }

    @Suppress("UNCHECKED_CAST")
    private fun relay(key: String, row: Waiting, attempt: Int): Unit = executor.execute {
        val left = row.since + keepMillis - time.now()
        val delivery = if (left <= 0) Delivery.UNKNOWN else
            try { if (send(row.message as M, key)) Delivery.SENT else Delivery.REJECTED } catch (_: Exception) { null }
        if (delivery == null) time.after(minOf(left, 50L shl minOf(attempt, 10))) { relay(key, row, attempt + 1) }
        else db.transaction { finished(key, delivery); rows[key] = null }
    }
}
