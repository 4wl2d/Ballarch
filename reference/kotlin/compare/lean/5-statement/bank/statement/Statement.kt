package bank.statement

import bank.account.Accounts
import bank.account.Entry
import bank.account.found
import bank.account.toBody
import shared.Route
import shared.month

data class Statement(val lines: List<Entry>, val sum: Long)

fun Accounts.statement(account: String, month: String): Statement? {
    val lines = history(account)?.filter { month(it.at) == month } ?: return null
    return Statement(lines, lines.sumOf { it.amount })
}

fun statementRoutes(accounts: Accounts) = listOf(
    Route("GET", "/accounts/{id}/statement/{month}") { args ->
        val statement = accounts.statement(args.text("id"), args.text("month"))
        found(statement?.let { all -> mapOf("lines" to all.lines.map { it.toBody() }, "sum" to all.sum) })
    },
)
