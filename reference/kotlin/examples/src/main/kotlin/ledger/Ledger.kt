package ledger

import ballarch.*
import java.io.Serializable

data class Pay(val from: Int, val to: Int, val amount: Int) : Serializable
data class To(val account: Int, val amount: Int) : Serializable
enum class No { limit, funds }

/** The conformance program (`conformance/README.md`). */
object Bank : Module("bank") {
    private val balance = cell<Int, Int>("balance", 1000, Merge.Sum)
    private val limit = cell<Int, Int>("limit", 500)
    private val most = cell<Int, Int>("most", 0, Merge.max())

    val pay = step<Pay, Int>("pay") {
        val limit = read(limit) { it.from }
        val from = update(balance) { it.from }
        val to = merge(balance) { it.to }
        val most = merge(most) { it.to }
        decide {
            if (it.amount > limit.value) refuse(No.limit)
            if (it.amount > from.value) refuse(No.funds)
            from.value -= it.amount
            val left = from.value
            to += it.amount
            most += it.amount
            left
        }
    }
    val give = step<To, Unit>("give") {
        merge(balance, { it.account }) { it.amount }
        merge(most, { it.account }) { it.amount }
    }
    val setLimit = step<To, Unit>("limit") { set(limit, { it.account }) { it.amount } }
    val look = query("look", balance)
    val reset = step<To, Unit>("reset") { set(balance, { it.account }) { it.amount } }
    val cells = step<Unit, List<Int>>("cells") {
        val balances = readAll(balance)
        val limits = readAll(limit)
        val mosts = readAll(most)
        decide {
            fun row(cells: Sequence<Pair<Int, Int>>, default: Int) = cells.toMap().let { m -> (0 until 16).map { m[it] ?: default } }
            row(balances.entries, 1000) + row(limits.entries, 500) + row(mosts.entries, 0)
        }
    }
}
