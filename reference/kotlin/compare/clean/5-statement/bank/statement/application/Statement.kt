package bank.statement.application

import bank.account.application.AccountQueries
import bank.account.domain.Entry
import shared.month

data class Statement(val lines: List<Entry>, val sum: Long)

interface GetStatement {
    fun statement(account: String, month: String): Statement?
}

class StatementService(private val accounts: AccountQueries) : GetStatement {
    override fun statement(account: String, month: String): Statement? {
        val lines = accounts.history(account)?.filter { month(it.at) == month } ?: return null
        return Statement(lines, lines.sumOf { it.amount })
    }
}
