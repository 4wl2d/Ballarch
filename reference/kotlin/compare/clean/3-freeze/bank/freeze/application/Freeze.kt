package bank.freeze.application

import bank.account.application.AccountQueries
import bank.account.application.Kind
import bank.account.application.Refused
import bank.account.application.SendMoneyCommand
import bank.account.application.TransferPolicy
import bank.account.application.UnitOfWork

interface FreezeAccount {
    fun freeze(account: String, frozen: Boolean): Refused?
}

interface FrozenRepository {
    fun isFrozen(account: String): Boolean
    fun save(account: String, frozen: Boolean)
}

class FreezeService(
    private val repository: FrozenRepository,
    private val accounts: AccountQueries,
    private val unit: UnitOfWork,
) : FreezeAccount, TransferPolicy {
    override fun freeze(account: String, frozen: Boolean): Refused? = unit.transaction {
        if (accounts.balance(account) == null) return@transaction Refused(Kind.MISSING, account)
        repository.save(account, frozen)
        null
    }

    override fun check(command: SendMoneyCommand, at: Long) =
        if (repository.isFrozen(command.from) || repository.isFrozen(command.to)) Refused(Kind.FORBIDDEN, "frozen") else null
}
