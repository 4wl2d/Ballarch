package bank.account.application

import bank.account.domain.Account
import bank.account.domain.Entry

interface AccountRepository {
    fun find(id: String): Account?

    /** Locks the accounts until the transaction ends, and then loads them. */
    fun loadForUpdate(ids: Set<String>): Map<String, Account>
    fun save(account: Account)
    fun append(entry: Entry): Long
    fun history(id: String): List<Entry>
}

interface UnitOfWork {
    fun <R> transaction(work: () -> R): R

    /** A transaction that gives the same [key] its first answer again, and null if the [input] is another one. */
    fun <R : Any> once(key: String?, input: Any, work: () -> R): R?

    /** Runs a part of a transaction; if it fails, its changes are dropped and the fault is reported. */
    fun attempt(work: () -> Unit)
}
