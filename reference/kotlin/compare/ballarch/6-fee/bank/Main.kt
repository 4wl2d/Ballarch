package bank

import ballarch.Ball
import bank.account.Accounts
import bank.account.Opening
import bank.account.routes
import bank.freeze.Freeze
import bank.freeze.routes
import bank.limit.Limit
import bank.mail.Mails
import bank.mail.routes
import bank.points.Points
import bank.points.routes
import bank.statement.Statements
import bank.statement.routes
import shared.Env
import shared.FEES
import shared.Request
import shared.Response
import shared.router

fun app(env: Env): (Request) -> Response {
    val accounts = Accounts(env.threshold)
    val limit = Limit(accounts)
    val points = Points(accounts)
    val freeze = Freeze(accounts)
    val mails = Mails(accounts, env.mailer)
    val statements = Statements(accounts)
    val ball = Ball(
        accounts,
        limit,
        points,
        freeze,
        mails,
        statements,
        store = env.store,
        time = env.time,
        executor = env.executor,
        onFault = env.onFault,
    )
    ball.run(accounts.open, Opening(FEES, 0))
    return router(
        listOf(
            accounts.routes(ball),
            points.routes(ball),
            freeze.routes(ball),
            mails.routes(ball),
            statements.routes(ball),
        ).flatten(),
    )
}
