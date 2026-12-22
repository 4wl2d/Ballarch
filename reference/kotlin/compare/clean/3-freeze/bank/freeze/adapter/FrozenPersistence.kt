package bank.freeze.adapter

import bank.freeze.application.FrozenRepository
import platform.Db

class FrozenPersistence(db: Db) : FrozenRepository {
    private val frozen = db.table<String, Boolean>("frozen")

    override fun isFrozen(account: String) = frozen[account] ?: false
    override fun save(account: String, frozen: Boolean) {
        this.frozen[account] = frozen
    }
}
