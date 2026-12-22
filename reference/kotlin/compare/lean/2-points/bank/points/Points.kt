package bank.points

import bank.account.Accounts
import bank.storage.Storage
import shared.Response
import shared.Route

class Points(storage: Storage, accounts: Accounts) {
    private val points = storage.table<String, Long>("points")

    init {
        accounts.listeners += { points[it.from] = points(it.from) + it.amount / 10 }
    }

    fun points(account: String) = points[account] ?: 0
}

fun Points.routes() = listOf(Route("GET", "/accounts/{id}/points") { Response(200, points(it.text("id"))) })
