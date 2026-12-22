package bank.limit.application

import bank.account.application.Kind
import bank.account.application.MoneySent
import bank.account.application.Refused
import bank.account.application.SendMoneyCommand
import bank.account.application.TransferListener
import bank.account.application.TransferPolicy
import shared.DAILY_LIMIT
import shared.DAY

interface SpentRepository {
    fun spent(account: String, day: Long): Long
    fun add(account: String, day: Long, amount: Long)
}

class DailyLimit(private val repository: SpentRepository) : TransferPolicy, TransferListener {
    override fun check(command: SendMoneyCommand, at: Long): Refused? {
        val spent = repository.spent(command.from, at / DAY)
        return if (spent + command.amount > DAILY_LIMIT) Refused(Kind.FORBIDDEN, "daily limit") else null
    }

    override fun on(event: MoneySent) = repository.add(event.from, event.at / DAY, event.amount)
}
