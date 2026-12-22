package bank.freeze

import bank.account.Accounts
import bank.account.Kind
import bank.account.Refused
import bank.account.toResponse
import bank.storage.Storage
import shared.Response
import shared.Route

class Freeze(private val storage: Storage, private val accounts: Accounts) {
    private val frozen = storage.table<String, Boolean>("frozen")

    init {
        accounts.policies += { transfer, _ ->
            if (frozen[transfer.from] == true || frozen[transfer.to] == true) Refused(Kind.FORBIDDEN, "frozen") else null
        }
    }

    fun freeze(account: String, freeze: Boolean): Refused? = storage.transaction {
        if (accounts.balance(account) == null) return@transaction Refused(Kind.MISSING, account)
        frozen[account] = freeze
        null
    }
}

fun Freeze.routes() = listOf("PUT" to true, "DELETE" to false).map { (method, frozen) ->
    Route(method, "/accounts/{id}/freeze") { freeze(it.text("id"), frozen)?.toResponse() ?: Response(200) }
}
