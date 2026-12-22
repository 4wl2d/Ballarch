package ballarch

import kotlin.test.*

private object Shelf : Module("shelf") {
    private val left = cell<String, Int>("left", 10, Merge.Sum)
    val take = step<Pair<String, Int>, Int>("take") { val c = update(left) { it.first }; decide { if (c.value < it.second) refuse("empty"); c.value -= it.second; c.value } }
    val of = step<String, Int>("of") { val c = read(left) { it }; decide { c.value } }
}

private object Desk2 : Module("desk2") {
    private val sales = cell<String, Int>("sales", 0, Merge.Sum)
    val sell = step<String, Int>("sell") { val take = include(Shelf.take) { it to 1 }; val n = merge(sales) { "all" }; decide { take().also { _ -> n += 1 } } }
    val sold = step<Unit, Int>("sold") { val n = read(sales) { "all" }; decide { n.value } }
}

private val sent = ArrayList<String>()
private val mail = Port<String, Unit>("mail", Access.Merge, repeats = true) { sent += it.request; Done(Unit) }

private object Log : Module("log") {
    private val taken = cell<String, Int>("taken", 0, Merge.Sum)
    private val low = cell<String, Boolean>("low", false)
    var bug = ""
    val told = step<Answer<String, Unit>, Unit>("told") { val l = set(low) { it.about }; decide { l to true } }
    init {
        react(Shelf.take) {
            val n = merge(taken) { if (bug == "key") error("bug in a key") else it.input.first }
            val left = include(Shelf.of) { it.input.first }
            val warn = calls(mail) { told }
            decide {
                n += it.input.second
                if (left() < 5) warn.call("low: ${it.input.first}", about = it.input.first)
                if (bug == "decision") error("bug in a reaction")
                if (bug == "todo") TODO("an Error, not an Exception")
                if (bug == "refusal") refuse("a reaction cannot")
            }
        }
    }
    val of = step<String, Pair<Int, Boolean>>("of") { val n = read(taken) { it }; val l = read(low) { it }; decide { n.value to l.value } }
}

private object Ban : Module("ban") {
    private val banned = cell<String, Boolean>("banned", false)
    val ban = step<String, Unit>("ban") { val b = set(banned) { it }; decide { b to true } }
    init { guard(Shelf.take) { val b = read(banned) { it.first }; decide { if (b.value) refuse("banned") } } }
}

class ModuleTest {
    private val world = World()
    @BeforeTest fun clear() { sent.clear(); Log.bug = "" }

    @Test fun `guards and reactions run wherever the host runs`() {
        val b = world.ball(Shelf, Desk2, Log, Ban)
        assertEquals(Accepted(9), b.run(Desk2.sell, "tea"))
        assertEquals(Accepted(8), b.run(Shelf.take, "tea" to 1))
        assertEquals(Accepted(2 to false), b.run(Log.of, "tea"))
        b.run(Ban.ban, "tea")
        assertEquals(Refused("banned"), b.run(Desk2.sell, "tea"))
        assertEquals(listOf<Any>(Accepted(8), Accepted(1), Accepted(2 to false)), listOf(b.run(Shelf.of, "tea"), b.run(Desk2.sold, Unit), b.run(Log.of, "tea")))
        Traces.keep("module-4", b.manifest, world.trace)
    }

    @Test fun `a reaction sees the changes of its host and may call`() {
        val b = world.ball(Shelf, Log)
        b.run(Shelf.take, "tea" to 6); world.settle()
        assertEquals(listOf("low: tea"), sent.toList())
        assertEquals(Accepted(6 to true), b.run(Log.of, "tea"))
        Traces.keep("module-2", b.manifest, world.trace)
    }

    @Test fun `a faulty reaction loses its own changes and calls only`() {
        for (bug in listOf("decision", "key", "todo", "refusal")) {
            Log.bug = bug
            val w = World(); val b = w.ball(Shelf, Desk2, Log)
            assertEquals(Accepted(9), b.run(Desk2.sell, "tea"), bug)
            assertEquals(Accepted(3), b.run(Shelf.take, "tea" to 6)); w.settle()
            assertEquals<List<Reply<*>>>(listOf(Accepted(1), Accepted(0 to false)), listOf(b.run(Desk2.sold, Unit), b.run(Log.of, "tea")), bug)
            assertEquals(emptyList<String>(), sent)
            assertEquals(2, w.faults.size)
            Traces.keep("module", b.manifest, w.trace)
        }
    }

    /** `First` and `third` react to one step, and `Second` to a step that `First` includes in its reaction. */
    @Test fun `all reactions run, also when their host is a part of a reaction`() {
        class First : Module("first") {
            private val n = cell<String, Int>("n", 0, Merge.Sum)
            val add = step<String, Unit>("add") { merge(n, { it }) { 1 } }
            init { react(Shelf.take) { val a = include(add) { it.input.first }; decide { a() } } }
            val of = query("of", n)
        }
        val first = First()
        class Second(bug: Boolean) : Module("second") {
            private val n = cell<String, Int>("n", 0, Merge.Sum)
            init { react(first.add) { val c = merge(n) { it.input }; decide { c += 1; if (bug) error("bug") } } }
            val of = query("of", n)
        }
        val third = object : Module("third") {
            private val n = cell<String, Int>("n", 0, Merge.Sum)
            init { react(Shelf.take) { merge(n, { it.input.first }) { it.input.second } } }
            val of = query("of", n)
        }
        for (bug in listOf(false, true)) {
            val second = Second(bug); val w = World(); val b = w.ball(Shelf, first, second, third)
            assertEquals(Accepted(9), b.run(Shelf.take, "tea" to 1))
            assertEquals(listOf(Accepted(1), Accepted(if (bug) 0 else 1)), listOf(b.run(first.of, "tea"), b.run(second.of, "tea")))
            assertEquals(Accepted(1), b.run(third.of, "tea"))
            assertEquals(if (bug) 1 else 0, w.faults.size)
            Traces.keep(if (bug) "nested-faulty" else "nested", b.manifest, w.trace)
        }
    }

    /** A reaction has not seen what happened before its module was added. */
    @Test fun `a new module fills its cells from a query of the old one`() {
        val sales = object : Module("sales") {
            private val sold = cell<String, Int>("sold", 0, Merge.Sum)
            val sell = step<Pair<String, Int>, Unit>("sell") { merge(sold, { it.first }) { it.second } }
            val all = step<Unit, Map<String, Int>>("all") { val s = readAll(sold); decide { s.entries.toMap() } }
        }
        val points = object : Module("points") {
            private val points = cell<String, Int>("points", 0, Merge.Sum)
            init { react(sales.sell) { merge(points, { it.input.first }) { it.input.second } } }
            private val put = step<Pair<String, Int>, Unit>("put") { set(points, { it.first }) { it.second } }
            val fill = step<Map<String, Int>, Unit>("fill") {
                val now = include(sales.all) { }
                val each = includeEach(put) { it.toList() }
                decide { if (now() != it) refuse("changed"); each() }
            }
            val of = query("of", points)
        }
        val w = World()
        w.ball(sales).let { it.run(sales.sell, "ann" to 20); it.run(sales.sell, "bob" to 5) }
        val b = w.ball(sales, points)
        fun all() = (b.run(sales.all, Unit) as Accepted).value
        assertEquals(Accepted(0), b.run(points.of, "ann"), "it starts with its default")
        val before = all()
        b.run(sales.sell, "ann" to 1) // as a timer may do in between
        assertEquals(Refused("changed"), b.run(points.fill, before))
        assertEquals(Accepted(Unit), b.run(points.fill, all()))
        b.run(sales.sell, "ann" to 2)
        assertEquals(listOf(Accepted(23), Accepted(5)), listOf(b.run(points.of, "ann"), b.run(points.of, "bob")))
        Traces.keep("late", b.manifest, w.trace)
    }

    /** A timer cannot include a step that has a guard. A call to the same Ball can run it, and hears of a refusal. */
    @Test fun `a timer runs a guarded step by a call`() {
        lateinit var ball: Ball
        val own = Port<String, Int>("own", Access.Update, keyForMillis = 86_400_000) { call ->
            when (val said = ball.run(Shelf.take, call.request to 1, Once(call.key!!))) {
                is Accepted -> Done(said.value)
                is Refused -> NotDone(said.reason)
            }
        }
        val queue = object : Module("queue") {
            private val outcomes = cell<String, Outcome<Int>?>("outcomes", null)
            private val ended: Step<Answer<String, Int>, Unit> = step("ended") { set(outcomes, { it.about }) { it.outcome } }
            private val next = step<String, Unit>("next") { val take = calls(own, ended); decide { take.call(it, about = it, key = it) } }
            val add = step<String, Unit>("add") { val l = later(next); decide { l(it, 1_000) } }
            val of = query("of", outcomes)
        }
        for ((banned, outcome, left) in listOf(Triple(false, Done(9), 9), Triple(true, NotDone("banned"), 10))) {
            fun start(w: World) {
                ball = w.ball(Shelf, Ban, queue)
                if (banned) ball.run(Ban.ban, "tea")
                ball.run(queue.add, "tea", Once("1")); w.settle()
            }
            World.everyCrash(::start) { w ->
                start(w)
                assertEquals<Reply<Any?>>(Accepted(outcome), ball.run(queue.of, "tea"))
                assertEquals(Accepted(left), ball.run(Shelf.of, "tea"))
                Traces.keep("own-call", ball.manifest, w.trace)
            }
        }
    }

    /** Law 4: with one more module, the old modules answer as before. */
    @Test fun `adding a module changes no old answer`() {
        fun run(vararg more: Module): List<Reply<Int>> {
            val w = World(); val b = w.ball(Shelf, Desk2, *more)
            val said = (0 until 30).map { i -> if (i % 3 == 0) b.run(Desk2.sell, "s${i % 2}") else b.run(Shelf.take, "s${i % 2}" to i % 4) } + b.run(Desk2.sold, Unit)
            Traces.keep("adding-${more.size}", b.manifest, w.trace)
            return said
        }
        assertEquals(run(), run(Log))
        assertEquals(run(), run(Log, Ban))
    }
}
