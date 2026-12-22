package bank

import bank.account.Accounts
import bank.account.routes
import bank.freeze.Freeze
import bank.freeze.routes
import bank.limit.Limit
import bank.mail.MailAdapter
import bank.mail.Mails
import bank.mail.routes
import bank.points.Points
import bank.points.routes
import bank.statement.statementRoutes
import bank.storage.DbStorage
import platform.Db
import shared.Env
import shared.FEES
import shared.Request
import shared.Response
import shared.router

fun app(env: Env): (Request) -> Response {
    val db = Db(env.store, env.time::now)
    val storage = DbStorage(db, env.onFault)
    val accounts = Accounts(storage, env.time::now, env.threshold)
    accounts.open(FEES, 0)
    Limit(storage, accounts)
    val points = Points(storage, accounts)
    val freeze = Freeze(storage, accounts)
    val mails = Mails(accounts, MailAdapter(db, env.time, env.executor, env.mailer))
    return router(
        listOf(
            accounts.routes(),
            points.routes(),
            freeze.routes(),
            mails.routes(),
            statementRoutes(accounts),
        ).flatten(),
    )
}
