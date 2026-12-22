package bank.account.application

import bank.account.domain.Entry

class SendMoneyService(
    private val accounts: AccountRepository,
    private val unit: UnitOfWork,
    private val now: () -> Long,
    private val threshold: Long,
) : SendMoney {
    override fun send(command: SendMoneyCommand, key: String?): SendMoneyResult =
        unit.once(key, command) { transfer(command) } ?: Refused(Kind.REUSED, "key")

    private fun transfer(command: SendMoneyCommand): SendMoneyResult {
        val (from, to, amount) = command
        if (amount <= 0) return Refused(Kind.INVALID, "amount")
        if (amount > threshold) return Refused(Kind.FORBIDDEN, "threshold")
        val loaded = accounts.loadForUpdate(setOf(from, to))
        val source = loaded[from] ?: return Refused(Kind.MISSING, from)
        val target = loaded[to] ?: return Refused(Kind.MISSING, to)
        if (!source.withdraw(amount)) return Refused(Kind.CONFLICT, "funds")
        val left = source.balance
        target.deposit(amount)
        loaded.values.forEach(accounts::save)
        val id = accounts.append(Entry(from, to, -amount, now()))
        accounts.append(Entry(to, from, amount, now()))
        return Sent(id, left)
    }
}
