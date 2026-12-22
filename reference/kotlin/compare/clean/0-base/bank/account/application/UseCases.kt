package bank.account.application

import bank.account.domain.Entry
import java.io.Serializable

interface OpenAccount {
    fun open(id: String, amount: Long): Refused?
}

interface SendMoney {
    fun send(command: SendMoneyCommand, key: String?): SendMoneyResult
}

interface AccountQueries {
    fun balance(id: String): Long?
    fun history(id: String): List<Entry>?
}

data class SendMoneyCommand(val from: String, val to: String, val amount: Long) : Serializable

sealed interface SendMoneyResult : Serializable
data class Sent(val id: Long, val left: Long) : SendMoneyResult
data class Refused(val kind: Kind, val reason: String) : SendMoneyResult
enum class Kind { INVALID, MISSING, FORBIDDEN, CONFLICT, REUSED }
