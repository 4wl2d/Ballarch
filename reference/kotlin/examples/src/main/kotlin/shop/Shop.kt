package shop

import ballarch.*

data class Line(val sku: String, val count: Int) : java.io.Serializable { init { require(count > 0) } }
data class Cart(val customer: String, val lines: List<Line>, val total: Long) : java.io.Serializable
enum class State { Waiting, Paid, Failed, Check }
data class Order(val cart: Cart, val state: State) : java.io.Serializable
data class Charge(val customer: String, val amount: Long) : java.io.Serializable

object Stock : Module("stock") {
    private val left = cell<String, Int>("left", 0, Merge.Sum)

    val take = step<Line, Unit>("take") {
        val here = update(left) { it.sku }
        decide { if (here.value < it.count) refuse("sold out: ${it.sku}"); here.value -= it.count }
    }
    val put = step<Line, Unit>("put") { merge(left, { it.sku }) { it.count } }
    val count = query("count", left)
}

lateinit var bank: (Call<Charge>) -> Outcome<String>
val charge = Port<Charge, String>("charge", Access.Update, keyForMillis = 86_400_000) { bank(it) }

object Orders : Module("orders") {
    private val orders = cell<Long, Order?>("orders", null)

    val place = step<Cart, Long>("place") {
        val take = includeEach(Stock.take) { it.lines }
        val order = set(orders) { newId() }
        val pay = calls(charge) { charged }
        decide { cart ->
            take()
            order to Order(cart, State.Waiting)
            pay.call(Charge(cart.customer, cart.total), about = order.key, key = "order-${order.key}")
            order.key
        }
    }
    val charged = step<Answer<Long, String>, Order>("charged") {
        val order = update(orders) { it.about }
        val back = includeEach(Stock.put) { if (it.outcome is NotDone) order.value!!.cart.lines else emptyList() }
        decide {
            back()
            val state = when (it.outcome) { is Done -> State.Paid; is NotDone -> State.Failed; is Unknown -> State.Check }
            order.value!!.copy(state = state).also { o -> order.value = o }
        }
    }
    val get = query("get", orders)
}

object Points : Module("points") {
    private val points = cell<String, Long>("points", 0, Merge.LongSum)

    init {
        react(Orders.charged) {
            merge(points, { it.reply.cart.customer }) { if (it.reply.state == State.Paid) it.reply.cart.total / 100 else 0 }
        }
    }
    val of = query("of", points)
}

object Limit : Module("limit") {
    init { guard(Orders.place) { decide { if (it.total > 100_000) refuse("too much") } } }
}
