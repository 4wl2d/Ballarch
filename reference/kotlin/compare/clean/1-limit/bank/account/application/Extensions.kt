package bank.account.application

/** May refuse a transfer. It runs while the sending account is locked. */
fun interface TransferPolicy {
    fun check(command: SendMoneyCommand, at: Long): Refused?
}

/** Runs in the transaction of an accepted transfer. If it fails, only its own changes are lost. */
fun interface TransferListener {
    fun on(event: MoneySent)
}

data class MoneySent(val id: Long, val from: String, val to: String, val amount: Long, val at: Long)
