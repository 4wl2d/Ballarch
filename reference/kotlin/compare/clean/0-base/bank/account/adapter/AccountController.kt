package bank.account.adapter

import bank.account.application.AccountQueries
import bank.account.application.Kind
import bank.account.application.OpenAccount
import bank.account.application.Refused
import bank.account.application.SendMoney
import bank.account.application.SendMoneyCommand
import bank.account.application.Sent
import bank.account.domain.Entry
import shared.Response
import shared.Route

class AccountController(private val open: OpenAccount, private val send: SendMoney, private val queries: AccountQueries) {
    val routes = listOf(
        Route("POST", "/accounts/{id}") {
            open.open(it.text("id"), it.number("amount"))?.toResponse() ?: Response(200)
        },
        Route("POST", "/transfers") {
            val command = SendMoneyCommand(it.text("from"), it.text("to"), it.number("amount"))
            when (val result = send.send(command, it.key)) {
                is Sent -> Response(200, mapOf("id" to result.id, "left" to result.left))
                is Refused -> result.toResponse()
            }
        },
        Route("GET", "/accounts/{id}") { found(queries.balance(it.text("id"))) },
        Route("GET", "/accounts/{id}/history") { args ->
            found(queries.history(args.text("id"))?.map { it.toBody() })
        },
    )
}

fun Refused.toResponse() = Response(
    when (kind) {
        Kind.INVALID -> 400
        Kind.MISSING -> 404
        Kind.FORBIDDEN -> 403
        Kind.CONFLICT -> 409
        Kind.REUSED -> 422
    },
    reason,
)

fun found(body: Any?) = if (body == null) Response(404) else Response(200, body)
fun Entry.toBody() = mapOf("other" to other, "amount" to amount, "at" to at)
