package bank.statement.adapter

import bank.account.adapter.found
import bank.account.adapter.toBody
import bank.statement.application.GetStatement
import bank.statement.application.Statement
import shared.Route

class StatementController(private val statements: GetStatement) {
    val routes = listOf(
        Route("GET", "/accounts/{id}/statement/{month}") {
            found(statements.statement(it.text("id"), it.text("month"))?.toBody())
        },
    )
}

fun Statement.toBody() = mapOf("lines" to lines.map { it.toBody() }, "sum" to sum)
