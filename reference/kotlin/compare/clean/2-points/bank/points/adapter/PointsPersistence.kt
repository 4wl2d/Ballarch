package bank.points.adapter

import bank.points.application.PointsRepository
import platform.Db

class PointsPersistence(db: Db) : PointsRepository {
    private val points = db.table<String, Long>("points")

    override fun points(account: String) = points[account] ?: 0
    override fun add(account: String, points: Long) = this.points.add(account, points)
}
