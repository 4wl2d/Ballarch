package bank.account.application

import bank.account.domain.Entry
import shared.FEE
import shared.FEES

class SendMoneyService(
    private val accounts: AccountRepository,
    private val unit: UnitOfWork,
    private val now: () -> Long,
    private val threshold: Long,
    private val policies: List<TransferPolicy>,
    private val listeners: List<TransferListener>,
) : SendMoney {
    override fun send(command: SendMoneyCommand, key: String?): SendMoneyResult =
        unit.once(key, command) { transfer(command) } ?: Refused(Kind.REUSED, "key")

    private fun transfer(command: SendMoneyCommand): SendMoneyResult {
        val (from, to, amount) = command
        val at = now()
        if (amount <= 0) return Refused(Kind.INVALID, "amount")
        if (amount > threshold) return Refused(Kind.FORBIDDEN, "threshold")
        val loaded = accounts.loadForUpdate(setOf(from, to), credited = setOf(FEES))
        val source = loaded[from] ?: return Refused(Kind.MISSING, from)
        val target = loaded[to] ?: return Refused(Kind.MISSING, to)
        policies.firstNotNullOfOrNull { it.check(command, at) }?.let { return it }
        if (!source.withdraw(amount + FEE)) return Refused(Kind.CONFLICT, "funds")
        val left = source.balance
        target.deposit(amount)
        loaded.values.forEach(accounts::save)
        accounts.credit(FEES, FEE)
        val id = accounts.append(Entry(from, to, -amount, at))
        accounts.append(Entry(to, from, amount, at))
        accounts.append(Entry(from, FEES, -FEE, at))
        accounts.append(Entry(FEES, from, FEE, at))
        val event = MoneySent(id, from, to, amount, at)
        listeners.forEach { unit.attempt { it.on(event) } }
        return Sent(id, left)
    }
}
