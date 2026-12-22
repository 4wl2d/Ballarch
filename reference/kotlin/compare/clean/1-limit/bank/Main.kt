package bank

import bank.account.adapter.AccountController
import bank.account.adapter.AccountPersistence
import bank.account.adapter.DbUnitOfWork
import bank.account.application.AccountService
import bank.account.application.SendMoneyService
import bank.limit.adapter.SpentPersistence
import bank.limit.application.DailyLimit
import platform.Db
import shared.Env
import shared.Request
import shared.Response
import shared.router

fun app(env: Env): (Request) -> Response {
    val db = Db(env.store, env.time::now)
    val unit = DbUnitOfWork(db, env.onFault)
    val accounts = AccountPersistence(db)
    val accountService = AccountService(accounts, unit)
    val dailyLimit = DailyLimit(SpentPersistence(db))
    val sendMoney = SendMoneyService(
        accounts,
        unit,
        env.time::now,
        env.threshold,
        policies = listOf(
            dailyLimit,
        ),
        listeners = listOf(
            dailyLimit,
        ),
    )
    return router(
        listOf(
            AccountController(accountService, sendMoney, accountService).routes,
        ).flatten(),
    )
}
