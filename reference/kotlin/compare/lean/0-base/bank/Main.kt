package bank

import bank.account.Accounts
import bank.account.routes
import bank.storage.DbStorage
import platform.Db
import shared.Env
import shared.Request
import shared.Response
import shared.router

fun app(env: Env): (Request) -> Response {
    val storage = DbStorage(Db(env.store, env.time::now))
    val accounts = Accounts(storage, env.time::now, env.threshold)
    return router(
        listOf(
            accounts.routes(),
        ).flatten(),
    )
}
