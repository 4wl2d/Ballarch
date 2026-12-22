package bank

import bank.account.adapter.AccountController
import bank.account.adapter.AccountPersistence
import bank.account.adapter.DbUnitOfWork
import bank.account.application.AccountService
import bank.account.application.SendMoneyService
import bank.limit.adapter.SpentPersistence
import bank.limit.application.DailyLimit
import bank.points.adapter.PointsController
import bank.points.adapter.PointsPersistence
import bank.points.application.PointsService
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
    val points = PointsService(PointsPersistence(db))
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
            points,
        ),
    )
    return router(
        listOf(
            AccountController(accountService, sendMoney, accountService).routes,
            PointsController(points).routes,
        ).flatten(),
    )
}
