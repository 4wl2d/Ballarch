package bank.account.domain

class Account(val id: String, balance: Long) {
    var balance = balance
        private set

    fun withdraw(amount: Long): Boolean {
        if (amount > balance) return false
        balance -= amount
        return true
    }

    fun deposit(amount: Long) {
        balance += amount
    }
}

/** One line in the history of [account]; [amount] is negative if money left it. */
data class Entry(val account: String, val other: String, val amount: Long, val at: Long)
