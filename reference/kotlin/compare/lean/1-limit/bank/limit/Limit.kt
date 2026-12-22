package bank.limit

import bank.account.Accounts
import bank.account.Kind
import bank.account.Refused
import bank.storage.Storage
import shared.DAILY_LIMIT
import shared.DAY

class Limit(storage: Storage, accounts: Accounts) {
    private val spent = storage.table<String, Long>("spent")
    private fun spent(account: String, at: Long) = spent["$account ${at / DAY}"] ?: 0

    init {
        accounts.policies += { transfer, at ->
            if (spent(transfer.from, at) + transfer.amount > DAILY_LIMIT) Refused(Kind.FORBIDDEN, "daily limit") else null
        }
        accounts.listeners += { spent["${it.from} ${it.at / DAY}"] = spent(it.from, it.at) + it.amount }
    }
}
