package bank.mail.adapter

import ballarch.Time
import bank.mail.application.MailPort
import java.util.concurrent.Executor
import platform.Db
import platform.Outbox
import shared.DAY
import shared.Mail
import shared.Mailer

class MailAdapter(db: Db, time: Time, executor: Executor, mailer: Mailer) : MailPort {
    private val states = db.table<Long, String>("mails")
    private val outbox = Outbox("outbox", db, time, executor, DAY, mailer::send) { transfer, delivery ->
        states[transfer.toLong()] = delivery.name
    }

    override fun send(transfer: Long, mail: Mail) {
        states[transfer] = "WAITING"
        outbox.put("$transfer", mail)
    }

    override fun state(transfer: Long) = states[transfer]
}
