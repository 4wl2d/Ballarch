package bank.account.adapter

import bank.account.application.AccountRepository
import bank.account.application.UnitOfWork
import bank.account.domain.Account
import bank.account.domain.Entry
import java.io.Serializable
import platform.Db

data class EntryRow(val account: String, val other: String, val amount: Long, val at: Long) : Serializable

object EntryMapper {
    fun toRow(entry: Entry) = EntryRow(entry.account, entry.other, entry.amount, entry.at)
    fun toDomain(row: EntryRow) = Entry(row.account, row.other, row.amount, row.at)
}

class AccountPersistence(private val db: Db) : AccountRepository {
    private val balances = db.table<String, Long>("balances")
    private val entries = db.table<Long, EntryRow>("entries") { it.account }

    override fun find(id: String) = balances[id]?.let { Account(id, it) }

    override fun loadForUpdate(ids: Set<String>, credited: Set<String>): Map<String, Account> {
        balances.lock((ids + credited).sorted(), onlyAdd = credited - ids)
        return ids.mapNotNull(::find).associateBy { it.id }
    }

    override fun save(account: Account) {
        balances[account.id] = account.balance
    }

    override fun credit(id: String, amount: Long) = balances.add(id, amount)

    override fun append(entry: Entry): Long {
        val id = db.nextId()
        entries[id] = EntryMapper.toRow(entry)
        return id
    }

    override fun history(id: String) = entries.where(id).map(EntryMapper::toDomain)
}

class DbUnitOfWork(private val db: Db, private val onFault: (String, Throwable) -> Unit) : UnitOfWork {
    override fun <R> transaction(work: () -> R) = db.transaction(work)
    override fun <R : Any> once(key: String?, input: Any, work: () -> R) = db.once(key, input, work)
    override fun attempt(work: () -> Unit) =
        try { db.savepoint(work) } catch (e: Exception) { onFault("listener", e) }
}
