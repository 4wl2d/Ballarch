package bank.freeze.adapter

import bank.account.adapter.toResponse
import bank.freeze.application.FreezeAccount
import shared.Args
import shared.Response
import shared.Route

class FreezeController(private val freeze: FreezeAccount) {
    val routes = listOf(
        Route("PUT", "/accounts/{id}/freeze") { change(it, true) },
        Route("DELETE", "/accounts/{id}/freeze") { change(it, false) },
    )

    private fun change(args: Args, frozen: Boolean) =
        freeze.freeze(args.text("id"), frozen)?.toResponse() ?: Response(200)
}
