package bank.account

import ballarch.Merge
import ballarch.Module
import java.io.Serializable
import shared.FEE
import shared.FEES

data class Opening(val id: String, val amount: Long) : Serializable
data class Transfer(val from: String, val to: String, val amount: Long) : Serializable
data class Sent(val id: Long, val left: Long) : Serializable

/** One line in the history of an account; [amount] is negative if money left it. */
data class Entry(val other: String, val amount: Long, val at: Long) : Serializable

data class Reason(val kind: Kind, val text: String) : Serializable
enum class Kind { INVALID, MISSING, FORBIDDEN, CONFLICT }

class Accounts(threshold: Long) : Module("accounts") {
    private val opened = cell<String, Boolean>("opened", false)
    private val balances = cell<String, Long>("balances", 0, Merge.LongSum)
    private val entries = cell<Pair<String, Long>, Entry?>("entries", null, group = { it.first })

    val open = step<Opening, Unit>("open") {
        val account = update(opened) { it.id }
        set(balances, { it.id }) { it.amount }
        decide {
            if (it.amount < 0) refuse(Reason(Kind.INVALID, "amount"))
            if (account.value) refuse(Reason(Kind.CONFLICT, "exists"))
            account.value = true
        }
    }

    val send = step<Transfer, Sent>("send") {
        val source = read(opened) { it.from }
        val target = read(opened) { it.to }
        val from = update(balances) { it.from }
        merge(balances, { it.to }) { it.amount }
        merge(balances, { FEES }) { FEE }
        val sent = set(entries) { it.from to newId() }
        set(entries, { it.to to newId() }) { Entry(it.from, it.amount, now) }
        set(entries, { it.from to newId() }) { Entry(FEES, -FEE, now) }
        set(entries, { FEES to newId() }) { Entry(it.from, FEE, now) }
        decide {
            if (it.amount <= 0) refuse(Reason(Kind.INVALID, "amount"))
            if (it.amount > threshold) refuse(Reason(Kind.FORBIDDEN, "threshold"))
            if (!source.value) refuse(Reason(Kind.MISSING, it.from))
            if (!target.value) refuse(Reason(Kind.MISSING, it.to))
            val left = from.value - it.amount - FEE
            if (left < 0) refuse(Reason(Kind.CONFLICT, "funds"))
            from.value = left
            sent to Entry(it.to, -it.amount, now)
            Sent(sent.key.second, left)
        }
    }

    val balance = step<String, Long>("balance") {
        val account = read(opened) { it }
        val balance = read(balances) { it }
        decide { if (account.value) balance.value else refuse(Reason(Kind.MISSING, it)) }
    }

    val history = step<String, List<Entry>>("history") {
        val account = read(opened) { it }
        val all = readAll(entries) { it }
        decide { id ->
            if (!account.value) refuse(Reason(Kind.MISSING, id))
            all.entries.sortedBy { it.first.second }.map { it.second!! }.toList()
        }
    }
}
