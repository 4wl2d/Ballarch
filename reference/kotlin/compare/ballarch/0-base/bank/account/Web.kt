package bank.account

import ballarch.Accepted
import ballarch.Ball
import ballarch.Once
import ballarch.Refused
import ballarch.Reply
import ballarch.Reused
import shared.Response
import shared.Route

fun Accounts.routes(ball: Ball) = listOf(
    Route("POST", "/accounts/{id}") { answer(ball.run(open, Opening(it.text("id"), it.number("amount")))) { null } },
    Route("POST", "/transfers") { args ->
        val transfer = Transfer(args.text("from"), args.text("to"), args.number("amount"))
        answer(ball.run(send, transfer, args.key?.let { Once(it) })) { mapOf("id" to it.id, "left" to it.left) }
    },
    Route("GET", "/accounts/{id}") { answer(ball.run(balance, it.text("id"))) },
    Route("GET", "/accounts/{id}/history") { args -> answer(ball.run(history, args.text("id"))) { all -> all.map { it.toBody() } } },
)

fun <R> answer(reply: Reply<R>, body: (R) -> Any? = { it }) = when (reply) {
    is Accepted -> Response(200, body(reply.value))
    is Refused -> when (val reason = reply.reason) {
        is Reason -> Response(
            when (reason.kind) {
                Kind.INVALID -> 400
                Kind.MISSING -> 404
                Kind.FORBIDDEN -> 403
                Kind.CONFLICT -> 409
            },
            reason.text,
        )
        is Reused -> Response(422, "key")
        else -> Response(503, "$reason")
    }
}

fun Entry.toBody() = mapOf("other" to other, "amount" to amount, "at" to at)
