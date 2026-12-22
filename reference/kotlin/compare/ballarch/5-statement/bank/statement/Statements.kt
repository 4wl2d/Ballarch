package bank.statement

import ballarch.Ball
import ballarch.Module
import bank.account.Accounts
import bank.account.Entry
import bank.account.answer
import bank.account.toBody
import java.io.Serializable
import shared.Route
import shared.month

data class Month(val account: String, val month: String) : Serializable
data class Statement(val lines: List<Entry>, val sum: Long) : Serializable

class Statements(accounts: Accounts) : Module("statements") {
    val of = step<Month, Statement>("of") {
        val history = include(accounts.history) { it.account }
        decide {
            val lines = history().filter { line -> month(line.at) == it.month }
            Statement(lines, lines.sumOf { line -> line.amount })
        }
    }
}

fun Statements.routes(ball: Ball) = listOf(
    Route("GET", "/accounts/{id}/statement/{month}") { args ->
        val statement = ball.run(of, Month(args.text("id"), args.text("month")))
        answer(statement) { all -> mapOf("lines" to all.lines.map { it.toBody() }, "sum" to all.sum) }
    },
)
