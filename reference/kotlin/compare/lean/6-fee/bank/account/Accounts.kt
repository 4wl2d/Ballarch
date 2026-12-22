package bank.account

import bank.storage.Storage
import java.io.Serializable
import shared.FEE
import shared.FEES

data class Transfer(val from: String, val to: String, val amount: Long) : Serializable

data class MoneySent(val id: Long, val from: String, val to: String, val amount: Long, val at: Long)

/** One line in the history of [account]; [amount] is negative if money left it. */
data class Entry(val account: String, val other: String, val amount: Long, val at: Long) : Serializable

sealed interface Result : Serializable
data class Sent(val id: Long, val left: Long) : Result
data class Refused(val kind: Kind, val reason: String) : Result
enum class Kind { INVALID, MISSING, FORBIDDEN, CONFLICT, REUSED }

class Accounts(private val storage: Storage, private val now: () -> Long, private val threshold: Long) {
    private val balances = storage.table<String, Long>("balances")
    private val entries = storage.table<Long, Entry>("entries") { it.account }

    /** May refuse a transfer. They run while the sending account is locked. */
    val policies = ArrayList<(Transfer, at: Long) -> Refused?>()

    /** Run in the transaction of an accepted transfer. If one fails, only its own changes are lost. */
    val listeners = ArrayList<(MoneySent) -> Unit>()

    fun open(id: String, amount: Long): Refused? = storage.transaction {
        balances.lock(id)
        if (amount < 0) return@transaction Refused(Kind.INVALID, "amount")
        if (balances[id] != null) return@transaction Refused(Kind.CONFLICT, "exists")
        balances[id] = amount
        null
    }

    fun send(transfer: Transfer, key: String?): Result =
        storage.once(key, transfer) { send(transfer) } ?: Refused(Kind.REUSED, "key")

    private fun send(transfer: Transfer): Result {
        val (from, to, amount) = transfer
        val at = now()
        if (amount <= 0) return Refused(Kind.INVALID, "amount")
        if (amount > threshold) return Refused(Kind.FORBIDDEN, "threshold")
        balances.lock(from, to, onlyAdd = setOf(FEES))
        val left = (balances[from] ?: return Refused(Kind.MISSING, from)) - amount - FEE
        if (balances[to] == null) return Refused(Kind.MISSING, to)
        policies.firstNotNullOfOrNull { it(transfer, at) }?.let { return it }
        if (left < 0) return Refused(Kind.CONFLICT, "funds")
        balances[from] = left
        balances[to] = balances[to]!! + amount
        balances.add(FEES, FEE)
        val id = storage.nextId()
        entries[id] = Entry(from, to, -amount, at)
        entries[storage.nextId()] = Entry(to, from, amount, at)
        entries[storage.nextId()] = Entry(from, FEES, -FEE, at)
        entries[storage.nextId()] = Entry(FEES, from, FEE, at)
        listeners.forEach { storage.attempt { it(MoneySent(id, from, to, amount, at)) } }
        return Sent(id, left)
    }

    fun balance(id: String) = balances[id]
    fun history(id: String) = balances[id]?.let { entries.where(id) }
}
