package bank.mail.application

import bank.account.application.MoneySent
import bank.account.application.TransferListener
import shared.Mail

interface GetMailState {
    fun state(transfer: Long): String?
}

interface MailPort {
    /** Sends the mail after the current transaction commits. */
    fun send(transfer: Long, mail: Mail)
    fun state(transfer: Long): String?
}

class NotifySender(private val mails: MailPort) : TransferListener, GetMailState {
    override fun on(event: MoneySent) = mails.send(event.id, Mail(event.from, "sent ${event.amount} to ${event.to}"))
    override fun state(transfer: Long) = mails.state(transfer)
}
