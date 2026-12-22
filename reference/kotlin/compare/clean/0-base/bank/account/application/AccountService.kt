package bank.account.application

import bank.account.domain.Account

class AccountService(private val accounts: AccountRepository, private val unit: UnitOfWork) : OpenAccount, AccountQueries {
    override fun open(id: String, amount: Long): Refused? = unit.transaction {
        if (amount < 0) return@transaction Refused(Kind.INVALID, "amount")
        if (accounts.loadForUpdate(setOf(id)).isNotEmpty()) return@transaction Refused(Kind.CONFLICT, "exists")
        accounts.save(Account(id, amount))
        null
    }

    override fun balance(id: String) = accounts.find(id)?.balance
    override fun history(id: String) = accounts.find(id)?.let { accounts.history(id) }
}
