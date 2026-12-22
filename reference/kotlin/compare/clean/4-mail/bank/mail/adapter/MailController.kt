package bank.mail.adapter

import bank.account.adapter.found
import bank.mail.application.GetMailState
import shared.Route

class MailController(private val mails: GetMailState) {
    val routes = listOf(
        Route("GET", "/transfers/{id}/mail") { found(mails.state(it.number("id"))) },
    )
}
