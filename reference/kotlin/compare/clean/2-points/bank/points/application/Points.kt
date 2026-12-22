package bank.points.application

import bank.account.application.MoneySent
import bank.account.application.TransferListener

interface GetPoints {
    fun points(account: String): Long
}

interface PointsRepository {
    fun points(account: String): Long
    fun add(account: String, points: Long)
}

class PointsService(private val repository: PointsRepository) : TransferListener, GetPoints {
    override fun on(event: MoneySent) = repository.add(event.from, event.amount / 10)
    override fun points(account: String) = repository.points(account)
}
