package bank

import bank.account.adapter.AccountController
import bank.account.adapter.AccountPersistence
import bank.account.adapter.DbUnitOfWork
import bank.account.application.AccountService
import bank.account.application.SendMoneyService
import bank.freeze.adapter.FreezeController
import bank.freeze.adapter.FrozenPersistence
import bank.freeze.application.FreezeService
import bank.limit.adapter.SpentPersistence
import bank.limit.application.DailyLimit
import bank.mail.adapter.MailAdapter
import bank.mail.adapter.MailController
import bank.mail.application.NotifySender
import bank.points.adapter.PointsController
import bank.points.adapter.PointsPersistence
import bank.points.application.PointsService
import bank.statement.adapter.StatementController
import bank.statement.application.StatementService
import platform.Db
import shared.Env
import shared.FEES
import shared.Request
import shared.Response
import shared.router

fun app(env: Env): (Request) -> Response {
    val db = Db(env.store, env.time::now)
    val unit = DbUnitOfWork(db, env.onFault)
    val accounts = AccountPersistence(db)
    val accountService = AccountService(accounts, unit)
    accountService.open(FEES, 0)
    val dailyLimit = DailyLimit(SpentPersistence(db))
    val points = PointsService(PointsPersistence(db))
    val freeze = FreezeService(FrozenPersistence(db), accountService, unit)
    val notifySender = NotifySender(MailAdapter(db, env.time, env.executor, env.mailer))
    val sendMoney = SendMoneyService(
        accounts,
        unit,
        env.time::now,
        env.threshold,
        policies = listOf(
            dailyLimit,
            freeze,
        ),
        listeners = listOf(
            dailyLimit,
            points,
            notifySender,
        ),
    )
    return router(
        listOf(
            AccountController(accountService, sendMoney, accountService).routes,
            PointsController(points).routes,
            FreezeController(freeze).routes,
            MailController(notifySender).routes,
            StatementController(StatementService(accountService)).routes,
        ).flatten(),
    )
}
