package bank.freeze

import ballarch.Ball
import ballarch.Module
import bank.account.Accounts
import bank.account.Kind
import bank.account.Reason
import bank.account.answer
import java.io.Serializable
import shared.Route

data class Change(val account: String, val frozen: Boolean) : Serializable

class Freeze(accounts: Accounts) : Module("freeze") {
    private val frozen = cell<String, Boolean>("frozen", false)

    init {
        guard(accounts.send) {
            val from = read(frozen) { it.from }
            val to = read(frozen) { it.to }
            decide { if (from.value || to.value) refuse(Reason(Kind.FORBIDDEN, "frozen")) }
        }
    }

    val change = step<Change, Unit>("change") {
        val balance = include(accounts.balance) { it.account }
        set(frozen, { it.account }) { it.frozen }
        decide { balance() }   // it refuses if there is no such account
    }
}

fun Freeze.routes(ball: Ball) = listOf("PUT" to true, "DELETE" to false).map { (method, frozen) ->
    Route(method, "/accounts/{id}/freeze") { answer(ball.run(change, Change(it.text("id"), frozen))) { null } }
}
