package bank.limit

import ballarch.Merge
import ballarch.Module
import bank.account.Accounts
import bank.account.Kind
import bank.account.Reason
import shared.DAILY_LIMIT
import shared.DAY

class Limit(accounts: Accounts) : Module("limit") {
    private val spent = cell<String, Long>("spent", 0, Merge.LongSum)

    init {
        guard(accounts.send) {
            val today = read(spent) { "${it.from} ${now / DAY}" }
            decide { if (today.value + it.amount > DAILY_LIMIT) refuse(Reason(Kind.FORBIDDEN, "daily limit")) }
        }
        react(accounts.send) { merge(spent, { "${it.input.from} ${now / DAY}" }) { it.input.amount } }
    }
}
