package shop

import ballarch.*
import kotlin.test.*

private var traces = 0
private fun keep(b: Ball, w: World) { // for judge.py
    val out = java.io.File("build/traces").apply { mkdirs() }
    out.resolve("shop.json").writeText(b.manifest.json())
    out.resolve("shop.${++traces}.jsonl").writeText(w.trace.joinToString("\n", postfix = "\n"))
}

class ShopTest {
    private val cart = Cart("ann", listOf(Line("tea", 2), Line("tea", 1), Line("cup", 1)), 1_200)

    @Test fun `every crash leaves one charge and one set of points`() {
        val kinds = listOf<(Int) -> Outcome<String>>({ Done("ok") }, { NotDone("declined") }, { if (it == 1) Unknown("timeout") else Done("ok") }, { if (it == 1) NotDone("busy", retry = true) else Done("ok") })
        for (kind in kinds) {
            val charged = HashSet<String>()
            val runs = World.everyCrash({ w ->
                charged.clear()
                bank = { c -> kind(c.attempt).also { if (it !is NotDone && charged.add(c.key!!)) w.trace += """{"effect":${c.id}}""" } }
                val b = w.ball(Stock, Orders, Points, Limit)
                b.run(Stock.put, Line("tea", 5)); b.run(Stock.put, Line("cup", 5))
                b.run(Orders.place, cart, Once("cart-1", "ann"))
                w.settle()
            }) { w ->
                val b = w.ball(Stock, Orders, Points, Limit)
                w.settle()
                if ((b.run(Stock.count, "cup") as Accepted).value == 0 || w.commits < 3 && w.crashed) return@everyCrash keep(b, w)
                val id = (b.run(Orders.place, cart, Once("cart-1", "ann")) as Accepted).value
                w.settle()
                val o = (b.run(Orders.get, id) as Accepted).value!!
                val paid = o.state == State.Paid
                assertNotEquals(State.Waiting, o.state)
                assertEquals(if (paid) setOf("order-$id") else emptySet(), charged)
                assertEquals(Accepted(if (paid) 12L else 0L), b.run(Points.of, "ann"))
                assertEquals(Accepted(if (paid) 2 else 5), b.run(Stock.count, "tea"))
                assertEquals(emptyList(), w.faults)
                keep(b, w)
            }
            assertEquals(9, runs)
        }
    }
    @Test fun `refusals change nothing`() {
        val w = World(); val b = w.ball(Stock, Orders, Points, Limit)
        b.run(Stock.put, Line("tea", 5))
        assertEquals(Refused("sold out: cup"), b.run(Orders.place, cart))
        assertEquals(Accepted(5), b.run(Stock.count, "tea"))
        assertEquals(Refused("too much"), b.run(Orders.place, cart.copy(total = 200_000)))
        keep(b, w)
    }
}
