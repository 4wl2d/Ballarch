package bank.limit.adapter

import bank.limit.application.SpentRepository
import platform.Db

class SpentPersistence(db: Db) : SpentRepository {
    private val spent = db.table<String, Long>("spent")

    override fun spent(account: String, day: Long) = spent["$account $day"] ?: 0
    override fun add(account: String, day: Long, amount: Long) = spent.add("$account $day", amount)
}
