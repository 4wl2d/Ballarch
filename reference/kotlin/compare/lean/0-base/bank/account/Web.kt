package bank.account

import shared.Response
import shared.Route

fun Accounts.routes() = listOf(
    Route("POST", "/accounts/{id}") { open(it.text("id"), it.number("amount"))?.toResponse() ?: Response(200) },
    Route("POST", "/transfers") {
        when (val result = send(Transfer(it.text("from"), it.text("to"), it.number("amount")), it.key)) {
            is Sent -> Response(200, mapOf("id" to result.id, "left" to result.left))
            is Refused -> result.toResponse()
        }
    },
    Route("GET", "/accounts/{id}") { found(balance(it.text("id"))) },
    Route("GET", "/accounts/{id}/history") { args -> found(history(args.text("id"))?.map { it.toBody() }) },
)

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
