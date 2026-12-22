# Guide: a shop in four modules

This guide builds the example in [`reference/kotlin/examples/.../shop/Shop.kt`](../reference/kotlin/examples/src/main/kotlin/shop/Shop.kt):
stock, orders with a payment, loyalty points and an order limit. The rules it follows are in the [specification](../spec/ballarch.md); this
page is not normative.

## 1. Name the cells

Write down what has to be remembered, and by whom. That is all of the design that comes before code.

| Module | Cells |
|---|---|
| `stock` | `left[sku]`: how many are left |
| `orders` | `orders[id]`: the cart and its state |
| `points` | `points[customer]` |

## 2. Write a step: first the footprint, then the decision

```kotlin
data class Line(val sku: String, val count: Int) : java.io.Serializable { init { require(count > 0) } }

object Stock : Module("stock") {
    private val left = cell<String, Int>("left", 0, Merge.Sum)

    val take = step<Line, Unit>("take") {
        val here = update(left) { it.sku }
        decide { if (here.value < it.count) refuse("sold out: ${it.sku}"); here.value -= it.count }
    }
    val put = step<Line, Unit>("put") { merge(left, { it.sku }) { it.count } }
}
```

Choose the access with two questions:

1. Does the decision depend on the old value? If not, use `set` for "it is now this" and `merge` for "this much more".
2. If it does, does the step change the value? If not, `read`; otherwise `update`.

`take` has to know the old value, because stock must not go below zero. `put` does not, so it is a `merge`: any number of returns can be
booked at once, and none of them waits. What it adds comes from the input alone, so it can stand next to the key, and no decision is left to
write. But nobody looks at a cell under `merge`, so the input has to be right by itself: `Line` refuses a count below 1.

## 3. Build larger steps from smaller ones

```kotlin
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
```

`take()` runs `Stock.take` for every line. If one line is sold out, the whole step refuses, and no line has been taken. Orders never touches
a stock cell and knows nothing about how stock is kept.

## 4. Call the outside world

A payment cannot be rolled back, so it is a call. The port says what the target does with a request:

```kotlin
val charge = Port<Charge, String>("charge", Access.Update, keyForMillis = 86_400_000) { call -> … }
```

A charge changes a balance depending on that balance: `Update`. The provider remembers keys for a day, so the machine may send again after a
timeout. It does so until the call is `withinMillis` old, 30 seconds unless you say otherwise, and then reports `Unknown`; give a longer
time to outlast an outage. Without `keyForMillis` it would send once and report `Unknown` if the line went dead.

The outcome arrives as the input of another step. All three outcomes have to be handled:

```kotlin
val charged = step<Answer<Long, String>, Order>("charged") {
    val order = update(orders) { it.about }
    val back = includeEach(Stock.put) { if (it.outcome is NotDone) order.value!!.cart.lines else emptyList() }
    decide {
        back()
        val state = when (it.outcome) { is Done -> State.Paid; is NotDone -> State.Failed; is Unknown -> State.Check }
        order.value!!.copy(state = state).also { o -> order.value = o }
    }
}
```

After `NotDone` the goods go back. After `Unknown` they do not, because the customer may have paid; the order waits for a person or for a
later message from the bank.

## 5. Add a module without editing one

```kotlin
object Points : Module("points") {
    private val points = cell<String, Long>("points", 0, Merge.LongSum)
    init {
        react(Orders.charged) {
            merge(points, { it.reply.cart.customer }) { if (it.reply.state == State.Paid) it.reply.cart.total / 100 else 0 }
        }
    }
}

object Limit : Module("limit") {
    init { guard(Orders.place) { decide { if (it.total > 100_000) refuse("too much") } } }
}
```

Use `react` for a consequence, `guard` for a condition. The points are booked in the same commit as the payment, so no crash can lose them.
They react to `charged` and not to `place`, because an order that is never paid earns none. Neither module is mentioned in `Orders`; the
program gets them by naming them once:

```kotlin
val shop = Ball(Stock, Orders, Points, Limit, store = FileStore(Path.of("shop.log")))
val reply = shop.run(Orders.place, cart, once = Once(key = requestId, by = customer))
```

`Once` makes a repeated request harmless: for 24 hours, or the `keepAnswersMillis` of the Ball, it gets the first answer again. After that
the step runs again.

In a shop that has been running for a year, `Points` would start at 0, because a reaction sees only what happens from now on.
[Section 6](../spec/ballarch.md#6-modules) of the specification says how a new module fills its cells, and the test
`a new module fills its cells from a query of the old one` in [`ModuleTest.kt`](../reference/kotlin/src/test/kotlin/ballarch/ModuleTest.kt)
shows it.

## 6. Test it by crashing it everywhere

```kotlin
World.everyCrash({ world -> /* run the scenario */ }) { world -> /* restart, repeat the request, check */ }
```

`World` stops the program before and after every write, starts it again on what the disk holds, and runs every decision twice to find hidden
inputs. The [test of the shop](../reference/kotlin/examples/src/test/kotlin/shop/ShopTest.kt) checks for a bank that accepts, declines, is
busy, or accepts and does not answer: one charge at most, points and stock to match. What fails in a timer, a reaction or a step that
receives an outcome is in `world.faults`; `everyCrash` fails if there is any. Without `everyCrash`, check the list yourself. The
[README of the library](../reference/kotlin/README.md#the-api-in-short) lists the calls that this guide does not show: timers, groups, and
what a port and `run` return.

## 7. Read what you have declared

`Manifest(listOf(Stock, Orders, Points, Limit)).json()` needs no running program. Write it to `shop.json` and ask
[`tools/ballarch.py`](../tools/ballarch.py):

| Command | Answer |
|---|---|
| `uses shop.json --of orders` | What a change of a module can reach |
| `waits shop.json` | Which steps wait for which |
| `repeat shop.json` | What may run again |
| `cuts shop.json` | Which module can move into its own process |
| `diff old.json shop.json` | What a new version breaks |

## 8. Show it on a screen

A screen shows cells and keeps no state of its own. `watch` calls it at once and after every change:

```kotlin
val watching = shop.watch(Orders.get, orderId) { reply -> … }
```

`State.Check` is not a failure: the payment may have happened. [mappings.md](../spec/mappings.md#screens) says what to show for each
outcome.

## 9. Start inside an existing system

1. Pick one place where two requests meet on a value, or where an effect must not happen twice.
2. Write the footprints as comments above the functions that are there. This alone often shows the read that nobody locks and the retry
   without a key.
3. Then choose who the machine is. It can be the database you have: [`reference/sql`](../reference/sql) shows how a footprint becomes
   statements. Or give these cells to a Ball of the library. Other code then reaches them only through its steps, and the rest of the system
   is outside, reached by calls.

The library keeps its cells in memory and in its own log, so one commit cannot cover a Ball and your database.

## Common mistakes

| Mistake | What goes wrong | Who finds it |
|---|---|---|
| `System.currentTimeMillis()` in a decision instead of `now` | The step is not repeatable | `World` runs it twice |
| Calling a client inside a decision | The effect happens even if the step refuses | Review; `World`, if the answers differ |
| `Merge` for a value that must not go below zero | Nobody checks the condition | Review: a condition needs to see, so it needs `update` |
| Checking in one step and changing in the next | Another step runs in between | Review: put both into one step |
| A counter in a singleton or a cache next to the cells | The machine cannot order it or restore it | Review; B1 |
| Treating `Unknown` as a failure | The customer pays and gets nothing | Crash test |
| A reaction where the host must stop | The host commits anyway | Review: use `guard` or `include` |
| One total cell that everybody updates | A queue of length one | `ballarch.py waits` |
