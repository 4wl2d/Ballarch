package bank.mail

import ballarch.Access
import ballarch.Answer
import ballarch.Ball
import ballarch.Done
import ballarch.Module
import ballarch.NotDone
import ballarch.Port
import ballarch.Unknown
import bank.account.Accounts
import bank.account.Kind
import bank.account.Reason
import bank.account.answer
import shared.DAY
import shared.Mail
import shared.Mailer
import shared.Route

class Mails(accounts: Accounts, mailer: Mailer) : Module("mails") {
    private val states = cell<Long, String>("states", "")
    private val mail = Port<Mail, Unit>("mail", Access.Update, withinMillis = DAY, keyForMillis = DAY) {
        if (mailer.send(it.request, it.key!!)) Done(Unit) else NotDone("rejected")
    }

    val answered = step<Answer<Long, Unit>, Unit>("answered") {
        set(states, { it.about }) {
            when (it.outcome) {
                is Done -> "SENT"
                is NotDone -> "REJECTED"
                is Unknown -> "UNKNOWN"
            }
        }
    }

    init {
        react(accounts.send) {
            set(states, { it.reply.id }) { "WAITING" }
            val send = calls(mail, answered)
            decide {
                val text = "sent ${it.input.amount} to ${it.input.to}"
                send.call(Mail(it.input.from, text), about = it.reply.id, key = "${it.reply.id}")
            }
        }
    }

    val state = step<Long, String>("state") {
        val state = read(states) { it }
        decide { state.value.ifEmpty { refuse(Reason(Kind.MISSING, "mail")) } }
    }
}

fun Mails.routes(ball: Ball) = listOf(Route("GET", "/transfers/{id}/mail") { answer(ball.run(state, it.number("id"))) })
