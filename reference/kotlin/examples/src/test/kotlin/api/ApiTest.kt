package api

import ballarch.*
import java.io.File
import java.io.Serializable
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

data class OrderId(val customer: String, val number: Int) : Serializable
data class Order(val item: String, val paid: Boolean = false) : Serializable

object Stock : Module("stock") {
    private val left = cell<String, Int>("left", 5, Merge.Sum)
    val take = step<String, Unit>("take") { merge(left, { it }) { -1 } }
    val count = query("count", left)
}

val ask = Port<String, Int>("ask", Access.Update) { call ->
    val value = call.request.length; val reason = "no ${call.request}"
    when {
        call.request == "tea" -> Done(value)
        call.request == "cup" -> NotDone(reason)
        call.attempt == 1 -> NotDone(reason, retry = true)
        else -> error("the line went dead")
    }
}

object Orders : Module("orders") {
    private val orders = cell<OrderId, Order?>("orders", null, group = { it.customer })
    private val outcomes = cell<String, Outcome<Int>?>("outcomes", null)

    val get = query("get", orders)
    val outcome = query("outcome", outcomes)
    val ofCustomer = step<String, Int>("ofCustomer") { val some = readAll(orders) { it }; decide { some.entries.count() } }
    val number = step<Unit, Int>("number") { val all = readAll(orders); decide { all.entries.count() } }

    val expire = step<OrderId, Unit>("expire") {
        val order = update(orders) { it }
        decide { if (order.value?.paid != true) order.value = null }
    }
    val pay = step<OrderId, Unit>("pay") {
        val order = update(orders) { it }
        decide { order.value = order.value?.copy(paid = true) ?: refuse("expired") }
    }
    val answered = step<Answer<String, Int>, Unit>("answered") { set(outcomes, { it.about }) { it.outcome } }
    val place = step<Pair<OrderId, String>, Unit>("place") {
        val order = set(orders) { it.first }
        val take = include(Stock.take) { it.second }
        val end = later { expire }
        val asks = calls(ask) { answered }
        decide { (input, item) -> order to Order(item); take(); asks.call(item, about = item); end(input, 600_000) }
    }
}

/** What the table in the README of the library shows. */
class ApiTest {
    @Test fun `it does what the table says`() {
        val w = World(); val b = w.ball(Stock, Orders)
        val one = OrderId("ann", 1)
        b.run(Orders.place, one to "tea"); b.run(Orders.place, OrderId("ann", 2) to "cup"); b.run(Orders.place, OrderId("bob", 1) to "mat")
        assertEquals(listOf(Accepted(2), Accepted(3)), listOf(b.run(Orders.ofCustomer, "ann"), b.run(Orders.number, Unit)))
        w.after(300_000) { assertEquals(Accepted(Unit), b.run(Orders.pay, one)) }
        w.settle()
        assertEquals(listOf(Accepted(1), Accepted(1)), listOf(b.run(Orders.ofCustomer, "ann"), b.run(Orders.number, Unit)))
        assertEquals(Refused("expired"), b.run(Orders.pay, OrderId("bob", 1)))
        assertEquals<Reply<Outcome<Int>?>>(Accepted(Done(3)), b.run(Orders.outcome, "tea"))
        assertEquals<Reply<Outcome<Int>?>>(Accepted(NotDone("no cup")), b.run(Orders.outcome, "cup"))
        assertIs<Unknown>((b.run(Orders.outcome, "mat") as Accepted).value)
        assertEquals(emptyList(), w.faults)
        val traces = File("build/traces").apply { mkdirs() } // for judge.py
        traces.resolve("api.json").writeText(b.manifest.json())
        traces.resolve("api.1.jsonl").writeText(w.trace.joinToString("\n", postfix = "\n"))
    }

    @Test fun `a file keeps it`() {
        val folder = Files.createTempDirectory("ballarch"); val path: Path = folder.resolve("shop.log")
        for (left in listOf(4, 3)) Ball(Stock, Orders, store = FileStore(path)).use { b ->
            b.run(Stock.take, "tea")
            assertEquals(Accepted(left), b.run(Stock.count, "tea"))
        }
        folder.toFile().deleteRecursively()
    }

    @Test fun `the table shows code that is here`() {
        val here = File("src/test/kotlin/api/ApiTest.kt").readText()
        val table = File("../README.md").readText().substringAfter("## The API in short").substringBefore("\n## ")
        val shown = Regex("`([^`]+)`").findAll(table).map { it.groupValues[1] }.filter { '(' in it && '…' !in it }.toList()
        assertTrue(shown.size > 10)
        assertEquals(emptyList(), shown.filter { it !in here && it !in listOf("Accepted(value)", "Refused(reason)") })
    }
}
