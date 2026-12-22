package ballarch

import kotlin.test.*

private data class Move(val from: String, val to: String, val n: Int) : java.io.Serializable

private object Bank : Module("bank") {
    private val balance = cell<String, Int>("balance", 0, Merge.Sum)
    private val most = cell<String, Int>("most", 0, Merge.max())
    private val alias = cell<String, String>("alias", "")
    private val note = cell<String, String?>("note", null)

    val give = step<Pair<String, Int>, Unit>("give") {
        val b = merge(balance) { it.first }
        val m = merge(most) { it.first }
        decide { b += it.second; m += it.second }
    }
    val move = step<Move, Int>("move") {
        val from = update(balance) { it.from }
        val to = merge(balance) { it.to }
        decide {
            if (from.value < it.n) refuse("funds")
            from.value -= it.n
            from.value.also { _ -> to += it.n }
        }
    }
    val all = step<List<Move>, List<Int>>("all") {
        val each = includeEach(move) { it }
        decide { each() }
    }
    val name = step<Pair<String, String>, Unit>("name") {
        val a = set(alias) { it.first }
        decide { a to it.second }
    }
    val giveTo = step<Pair<String, Int>, String>("giveTo") {
        val a = read(alias) { it.first }
        val b = merge(balance) { a.value }
        decide { b += it.second; b.key }
    }
    val nameAndGive = step<Triple<String, String, Int>, String>("nameAndGive") {
        val name = include(name) { it.first to it.second }
        val give = include(giveTo) { it.first to it.third }
        decide { name(); give() }
    }
    /** Each of these changes an alias, and then uses a line that came from it. */
    val nameThenMerge = step<Triple<String, String, Int>, String>("nameThenMerge") {
        val a = update(alias) { it.first }
        val b = merge(balance) { a.value }
        decide { a.value = it.second; b += it.third; b.key }
    }
    val nameThenInclude = step<Triple<String, String, Int>, Unit>("nameThenInclude") {
        val a = update(alias) { it.first }
        val give = include(give) { a.value to it.third }
        decide { a.value = it.second; give() }
    }
    val nameThenEach = step<Triple<String, String, Int>, Unit>("nameThenEach") {
        val a = update(alias) { it.first }
        val give = includeEach(give) { listOf(a.value to it.third) }
        decide { a.value = it.second; give() }
    }
    val nameThenChain = step<Triple<String, String, Int>, Unit>("nameThenChain") {
        val a = update(alias) { it.first }
        val next = read(alias) { a.value }
        val b = merge(balance) { next.value }
        decide { a.value = it.second; b += it.third }
    }
    val catches = step<Move, Int>("catches") { val m = include(move) { it }; decide { runCatching { m() }; 5 } }
    val catchesOwn = step<Int, Int>("catchesOwn") { val b = update(balance) { "a" }; decide { b.value = it; runCatching { refuse("own") }; 5 } }
    val noteOf = query("noteOf", note)
    val of = step<String, Int>("of") { val b = read(balance) { it }; decide { b.value } }
    val most_ = step<String, Int>("mostOf") { val m = read(most) { it }; decide { m.value } }
    val total = step<Unit, Int>("total") { val b = readAll(balance); decide { b.entries.sumOf { it.second } } }
    val ids = step<Unit, Pair<Long, Long>>("ids") { val b = merge(balance) { "ids" }; decide { b += 1; newId() to newId() } }
    val manyIds = step<Int, List<Long>>("manyIds") { val b = merge(balance) { "ids" }; decide { n -> b += 1; List(n) { newId() } } }
    val dirty = step<String, Unit>("dirty") { val b = update(balance) { it }; decide { b.value = System.nanoTime().toInt() } }
    private var runs = 0
    val dirtyRefusal = step<String, Int>("dirtyRefusal") { val b = merge(balance) { it }; decide { b += 1; if (runs++ % 2 == 1) refuse("odd"); 1 } }
    val dirtyRead = step<String, Int>("dirtyRead") { val b = read(balance) { it }; decide { b.value + runs++ } }
    val broken = step<String, Unit>("broken") { val b = update(balance) { it }; decide { b.value = 1; error("bug") } }
}

class StepTest {
    private val world = World()
    private val ball = world.ball(Bank).apply { run(Bank.give, "a" to 100); run(Bank.give, "b" to 10) }
    private fun of(who: String) = (ball.run(Bank.of, who) as Accepted).value

    @Test fun `a refusal changes nothing`() {
        assertEquals(Refused("funds"), ball.run(Bank.move, Move("a", "b", 101)))
        assertEquals(listOf(100, 10), listOf(of("a"), of("b")))
        assertEquals(Accepted(70), ball.run(Bank.move, Move("a", "b", 30)))
        assertEquals(listOf(70, 40), listOf(of("a"), of("b")))
    }

    @Test fun `both accesses may name one cell`() {
        assertEquals(Accepted(60), ball.run(Bank.move, Move("a", "a", 40)))
        assertEquals(100, of("a"))
        assertEquals(Refused("funds"), ball.run(Bank.move, Move("a", "a", 101)))
    }

    @Test fun `included steps see each other's changes and stand or fall together`() {
        assertEquals(Accepted(listOf(40, 60)), ball.run(Bank.all, listOf(Move("a", "b", 60), Move("b", "a", 10))))
        assertEquals(listOf(50, 60), listOf(of("a"), of("b")))
        assertEquals(Refused("funds"), ball.run(Bank.all, listOf(Move("a", "b", 50), Move("a", "b", 1))))
        assertEquals(listOf(50, 60), listOf(of("a"), of("b")))
    }

    @Test fun `a key that an earlier part changed is resolved again`() {
        ball.run(Bank.name, "x" to "a")
        assertEquals(Accepted("b"), ball.run(Bank.nameAndGive, Triple("x", "b", 5)))
        assertEquals(listOf(100, 15), listOf(of("a"), of("b")))
    }

    @Test fun `what came from a value that the step changed is resolved again`() {
        for ((i, s) in listOf(Bank.nameThenMerge, Bank.nameThenInclude, Bank.nameThenEach).withIndex()) {
            ball.run(Bank.name, "x" to "a")
            ball.run(s, Triple("x", "b", 5))
            assertEquals(listOf(100, 10 + 5 * (i + 1)), listOf(of("a"), of("b")), "$s")
        }
        ball.run(Bank.name, "x" to "y"); ball.run(Bank.name, "y" to "a"); ball.run(Bank.name, "z" to "c")
        ball.run(Bank.nameThenChain, Triple("x", "z", 5))
        assertEquals(listOf(100, 5), listOf(of("a"), of("c")))
    }

    @Test fun `a decision cannot catch a refusal`() {
        assertEquals(Refused("funds"), ball.run(Bank.catches, Move("a", "b", 101)))
        assertEquals(Refused("own"), ball.run(Bank.catchesOwn, 7))
        assertEquals(100, of("a"))
    }

    @Test fun `the trace says what a step saw and did`() {
        ball.run(Bank.move, Move("a", "b", 30))
        val did = """["see","bank.balance[a]",100],["see","bank.balance[a]",100],["set","bank.balance[a]",70],["see","bank.balance[a]",70],["+","bank.balance[b]",30]"""
        assertEquals("""{"step":"bank.move","do":[$did],"reply":70}""", world.trace.last { "step" in it })
    }

    @Test fun `a reply may be null`() { assertEquals<Reply<String?>>(Accepted(null), ball.run(Bank.noteOf, "a")) }

    @Test fun `merge uses the operator of the kind`() {
        ball.run(Bank.give, "a" to 7)
        assertEquals(Accepted(100), ball.run(Bank.most_, "a"))
        assertEquals(Accepted(117), ball.run(Bank.total, Unit))
    }

    @Test fun `keys and queries only read`() {
        val m = object : Module("m") {
            private val n = cell<Int, Int>("n", 0, Merge.Sum)
            val of = query("of", n)
            private val add = step<Int, Int>("add") { val c = merge(n) { it }; decide { c += 1; it } }
            val id = step<Int, Long>("id") { val c = read(n) { it }; decide { newId() + c.value } }
            val bad = listOf(
                step<Int, Int>("changes") { val x = update(n) { it }; val y = read(n) { x.value = 1; it }; decide { y.value } },
                step<Int, Int>("runs") { val x = include(add) { it }; val y = read(n) { x() }; decide { y.value } },
                step<Int, Int>("readsAll") { val x = readAll(n); val y = read(n) { x.entries.count() }; decide { y.value } },
            )
        }
        val w = World(); val b = w.ball(m)
        for (bad in m.bad + m.id) assertFailsWith<IllegalStateException>("$bad") { b.run(bad, 4) }
        assertEquals(Accepted(0), b.run(m.of, 4))
        Traces.keep("keys", b.manifest, w.trace)
    }

    @Test fun `ids never repeat, not even after a restart`() {
        val seen = HashSet<Long>()
        var b = ball
        repeat(3) { repeat(5) { (b.run(Bank.ids, Unit) as Accepted).value.let { assertTrue(seen.add(it.first) && seen.add(it.second)) } }; b = world.ball(Bank) }
    }

    @Test fun `one step may take more ids than are left in a block`() {
        val seen = HashSet<Long>(); val disk = World()
        fun take(b: Ball, n: Int) = assertTrue((b.run(Bank.manyIds, n) as Accepted).value.all(seen::add))
        Ball(Bank, store = disk).let { take(it, (1 shl 20) - 2_000); take(it, 3_000) }
        take(Ball(Bank, store = disk), 3_000)
    }

    @Test fun `an impure decision is caught`() {
        for (s in listOf(Bank.dirty, Bank.dirtyRefusal, Bank.dirtyRead)) assertFailsWith<IllegalStateException>("$s") { ball.run(s, "a") }
        assertEquals(100, of("a"))
    }

    /** No caller hears of these. */
    @Test fun `everyCrash fails if a follow-up or a reaction does`() {
        for (bug in listOf("timer", "reaction", "impure", "")) {
            val m = object : Module("m") {
                private val n = cell<Int, Long>("n", 0)
                val ring = step<Int, Unit>("ring") {
                    val c = set(n) { it }
                    decide { if (bug == "timer") error("bug"); c to if (bug == "impure") System.nanoTime() else 1 }
                }
                val set = step<Int, Unit>("set") { val l = later(ring); decide { l(it, 500) } }
                init { react(set) { decide { if (bug == "reaction") error("bug") } } }
            }
            val run = {
                World.everyCrash({ w -> w.ball(m).run(m.set, 1); w.settle() }) { w ->
                    val b = w.ball(m); w.settle()
                    Traces.keep("faults", b.manifest, w.trace)
                }
            }
            if (bug == "") assertEquals(5, run()) else assertTrue("faults: [m." in assertFailsWith<AssertionError>(bug) { run() }.message!!)
        }
    }

    @Test fun `everyCrash lets a scenario expect what a crash prevents, and nothing that is wrong`() {
        val m = object : Module("m") {
            private val n = cell<Int, Int>("n", 0)
            val ring = step<Int, Unit>("ring") { set(n, { it }) { 1 } }
            val start = step<Int, Unit>("start") { val l = later(ring); decide { l(it, 500) } }
            val of = query("of", n)
        }
        fun runs(expected: Int) = World.everyCrash({ w -> val b = w.ball(m); b.run(m.start, 1); w.settle(); assertEquals(Accepted(expected), b.run(m.of, 1)) }) {}
        assertEquals(5, runs(1))
        assertFailsWith<AssertionError> { runs(2) }
    }

    @Test fun `a key passes through the codec of a World`() {
        class Seat(val n: Int)
        val m = object : Module("m") { private val free = cell<Seat, Int>("free", 0); val put = step<Seat, Unit>("put") { set(free, { it }) { 1 } } }
        assertFailsWith<IllegalStateException> { World().ball(m).run(m.put, Seat(1)) }
    }

    @Test fun `a group is declared with its kind, which may have an operator`() {
        class M(by: ((Pair<String, Int>) -> Any)?) : Module("m") {
            private val sums = cell<Pair<String, Int>, Long>("sums", 0, Merge.LongSum, group = by)
            val add = step<Pair<String, Int>, Unit>("add") { merge(sums, { it }) { 1 } }
            val all = step<String, Long>("all") { val a = readAll(sums) { it }; decide { a.entries.sumOf { it.second } } }
        }
        assertTrue("m.sums has no group" in assertFailsWith<IllegalArgumentException> { M(null) }.message!!)
        val m = M { it.first }; val w = World(); val b = w.ball(m)
        for (at in listOf("a" to 1, "a" to 2, "b" to 1, "a" to 1)) b.run(m.add, at)
        assertEquals(listOf(Accepted(3L), Accepted(1L), Accepted(0L)), listOf("a", "b", "c").map { b.run(m.all, it) })
        Traces.keep("sums-in-groups", b.manifest, w.trace)
    }

    @Test fun `a step uses only what it declares`() {
        val m = object : Module("m") {
            private val n = cell<Int, Int>("n", 0)
            lateinit var line: Update<Int, Int, Int>
            val first = step<Int, Unit>("first") { line = update(n) { it }; decide { line.value = 1 } }
            val second = step<Int, Unit>("second") { update(n) { it + 1 }; decide { line.value = 2 } }
            val of = query("of", n)
        }
        val w = World(); val b = w.ball(m)
        b.run(m.first, 1)
        assertFailsWith<IllegalStateException> { b.run(m.second, 1) }
        assertEquals(listOf(Accepted(1), Accepted(0)), listOf(b.run(m.of, 1), b.run(m.of, 2)))
        Traces.keep("other-lines", b.manifest, w.trace)
    }

    @Test fun `a step cannot use the Ball`() {
        lateinit var b: Ball
        val m = object : Module("m") {
            private val n = cell<Int, Int>("n", 0)
            val of = query("of", n)
            val bad = listOf<Frame.() -> Unit>({ b.run(of, 1) }, { b.run(put, 1) }, { b.watch(of, 1) {} }, { b.close() }).withIndex().flatMap { (i, act) ->
                listOf(step<Int, Unit>("writes$i") { val c = set(n) { it }; decide { c to 1; act() } }, step<Int, Unit>("reads$i") { val c = read(n) { it }; decide { c.value; act() } })
            }
            val put: Step<Int, Unit> = step("put") { set(n, { it }) { 5 } }
        }
        b = Ball(m)
        for (bad in m.bad) assertFailsWith<IllegalStateException>("$bad") { b.run(bad, 1) }
        assertEquals(Accepted(0), b.run(m.of, 1))
    }

    @Test fun `a step of another Ball is not run`() {
        val stranger = object : Module("bank") { private val n = cell<Int, Int>("n", 0); val of = query("of", n) }
        assertFailsWith<IllegalArgumentException> { ball.watch(stranger.of, 1) {} }
        assertFailsWith<IllegalArgumentException> { ball.run(stranger.of, 1) }
        assertFailsWith<IllegalArgumentException> { ball.watch(Bank.ids, Unit) {} }
    }

    @Test fun `a fault in a decision undoes it and reaches the caller`() {
        assertEquals("bug", assertFailsWith<IllegalStateException> { ball.run(Bank.broken, "a") }.message)
        assertEquals(100, of("a"))
    }

    @Test fun `a key repeats the answer, refusals included`() {
        val once = Once("k", "ann")
        assertEquals(Accepted(70), ball.run(Bank.move, Move("a", "b", 30), once))
        assertEquals(Accepted(70), ball.run(Bank.move, Move("a", "b", 30), once))
        assertEquals("""{"step":"bank.move","key":"3 ann k","do":[],"reply":70}""", world.trace.last())
        assertEquals(Refused(Reused.KeyUsedWithAnotherInput), ball.run(Bank.move, Move("a", "b", 31), once))
        assertEquals(Accepted(40), ball.run(Bank.move, Move("a", "b", 30), Once("k", "bob")))
        assertEquals(Accepted(40), ball.run(Bank.of, "a", once)) // the key belongs to the step too
        val no = Once("no", "ann")
        assertEquals(Refused("funds"), ball.run(Bank.move, Move("a", "b", 1_000), no))
        ball.run(Bank.give, "a" to 2_000)
        assertEquals(Refused("funds"), ball.run(Bank.move, Move("a", "b", 1_000), no))
        val again = world.ball(Bank)
        assertEquals(Accepted(70), again.run(Bank.move, Move("a", "b", 30), once))
        world.after(24 * 3_600_000L) {}
        world.settle()
        assertEquals(Accepted(2_010), again.run(Bank.move, Move("a", "b", 30), once))
        assertTrue("""{"forget":["bank.move","3 ann k"]}""" in world.trace)
    }

    @Test fun `an answer can be kept for ever`() {
        val b = Ball(Bank, time = world, keepAnswersMillis = Long.MAX_VALUE)
        repeat(2) { assertEquals(Accepted(Unit), b.run(Bank.give, "a" to 5, Once("k"))) }
        assertEquals(Accepted(5), b.run(Bank.of, "a"))
    }

    @Test fun `a watch shows the first and every later answer`() {
        val shown = ArrayList<Int>()
        val watch = ball.watch(Bank.of, "new") { shown += (it as Accepted).value }
        val totals = ArrayList<Int>()
        ball.watch(Bank.total, Unit) { totals += (it as Accepted).value }
        world.settle()
        ball.run(Bank.give, "new" to 1); world.settle()
        ball.run(Bank.give, "a" to 1); world.settle()
        ball.run(Bank.give, "new" to 1); ball.run(Bank.give, "new" to 1); world.settle()
        assertEquals(listOf(0, 1, 3), shown)
        assertEquals(listOf(110, 111, 112, 114), totals)
        watch.close()
        ball.run(Bank.give, "new" to 1); world.settle()
        assertEquals(listOf(0, 1, 3), shown)
    }

    @Test fun `a watch goes on after a fault, unless it was the first`() {
        val m = object : Module("m") {
            private val a = cell<Int, Int>("a", 1)
            val put = step<Pair<Int, Int>, Unit>("put") { set(a, { it.first }) { it.second } }
            val next = step<Unit, Int>("next") { val x = read(a) { 1 }; val y = read(a) { x.value }; decide { if (y.value == 0) error("zero"); y.value } }
        }
        val world = World(); val b = world.ball(m); val shown = ArrayList<Reply<Int>>()
        b.run(m.put, 2 to 0); b.watch(m.next, Unit, shown::add)
        b.run(m.put, 1 to 2); world.settle()
        assertEquals(1, world.faults.size)
        b.run(m.put, 2 to 5); world.settle()
        assertEquals(listOf<Reply<Int>>(Accepted(1), Accepted(5)), shown)
        b.run(m.put, 2 to 0); world.settle()
        assertFailsWith<IllegalStateException> { b.watch(m.next, Unit) { shown += Refused("$it") } }
        b.run(m.put, 2 to 6); world.settle()
        assertEquals(listOf<Reply<Int>>(Accepted(1), Accepted(5), Accepted(6)), shown)
        Traces.keep("watch", b.manifest, world.trace)
    }

    @AfterTest fun keep() = Traces.keep("step", ball.manifest, world.trace)
}
