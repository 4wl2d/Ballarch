package bank

import ballarch.Ball
import bank.account.Accounts
import bank.account.routes
import bank.limit.Limit
import bank.points.Points
import bank.points.routes
import shared.Env
import shared.Request
import shared.Response
import shared.router

fun app(env: Env): (Request) -> Response {
    val accounts = Accounts(env.threshold)
    val limit = Limit(accounts)
    val points = Points(accounts)
    val ball = Ball(
        accounts,
        limit,
        points,
        store = env.store,
        time = env.time,
        executor = env.executor,
        onFault = env.onFault,
    )
    return router(
        listOf(
            accounts.routes(ball),
            points.routes(ball),
        ).flatten(),
    )
}
