package bank.mail

import bank.account.Accounts
import bank.account.found
import shared.Mail
import shared.Route

interface MailPort {
    /** Sends the mail after the current transaction commits. */
    fun send(transfer: Long, mail: Mail)
    fun state(transfer: Long): String?
}

class Mails(accounts: Accounts, private val port: MailPort) {
    init {
        accounts.listeners += { port.send(it.id, Mail(it.from, "sent ${it.amount} to ${it.to}")) }
    }

    fun state(transfer: Long) = port.state(transfer)
}

fun Mails.routes() = listOf(Route("GET", "/transfers/{id}/mail") { found(state(it.number("id"))) })
