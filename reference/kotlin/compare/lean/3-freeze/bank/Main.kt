package bank

import bank.account.Accounts
import bank.account.routes
import bank.freeze.Freeze
import bank.freeze.routes
import bank.limit.Limit
import bank.points.Points
import bank.points.routes
import bank.storage.DbStorage
import platform.Db
import shared.Env
import shared.Request
import shared.Response
import shared.router

fun app(env: Env): (Request) -> Response {
    val storage = DbStorage(Db(env.store, env.time::now), env.onFault)
    val accounts = Accounts(storage, env.time::now, env.threshold)
    Limit(storage, accounts)
    val points = Points(storage, accounts)
    val freeze = Freeze(storage, accounts)
    return router(
        listOf(
            accounts.routes(),
            points.routes(),
            freeze.routes(),
        ).flatten(),
    )
}
