package bank.points

import ballarch.Ball
import ballarch.Merge
import ballarch.Module
import bank.account.Accounts
import bank.account.answer
import shared.Route

class Points(accounts: Accounts) : Module("points") {
    private val points = cell<String, Long>("points", 0, Merge.LongSum)

    init {
        react(accounts.send) { merge(points, { it.input.from }) { it.input.amount / 10 } }
    }

    val of = query("of", points)
}

fun Points.routes(ball: Ball) = listOf(Route("GET", "/accounts/{id}/points") { answer(ball.run(of, it.text("id"))) })
