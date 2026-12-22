package bank.points.adapter

import bank.points.application.GetPoints
import shared.Response
import shared.Route

class PointsController(private val points: GetPoints) {
    val routes = listOf(
        Route("GET", "/accounts/{id}/points") { Response(200, points.points(it.text("id"))) },
    )
}
