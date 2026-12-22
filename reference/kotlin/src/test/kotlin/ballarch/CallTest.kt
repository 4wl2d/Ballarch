package ballarch

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*

private data class Order(val port: Int, val about: String, val value: Int, val to: String? = null) : java.io.Serializable

/** A target outside the Ball. It counts what really happens, and [plan] decides what the Ball gets to hear. */
private class Target {
    val effects = ArrayList<Pair<String, Int>>()
    var value = 0
    var plan: (attempt: Int) -> String = { "ok" }
    var attempts = 0
    var trace: MutableList<String>? = null

    fun hit(kind: Access, c: Call<Int>): Outcome<Int> {
        attempts++
        val said = plan(c.attempt)
        val known = c.key != null && effects.any { it.first == c.key }
        if (said == "no") return if (known) Done(value) else NotDone("no")
        if (said == "busy") return NotDone("busy", retry = true)
        if (said != "lost" && !known && kind != Access.Read) { trace?.add("""{"effect":${c.id}}"""); effects += (c.key ?: "") to c.request; value = if (kind == Access.Set) c.request else value + c.request }
        if (said == "silent" || said == "lost") throw java.io.IOException("timeout")
        if (said == "todo") TODO("an Error, not an Exception")
        return Done(value)
    }
}

private val target = Target()
private val ports = listOf(
    Port<Int, Int>("look", Access.Read, withinMillis = 1_000) { target.hit(Access.Read, it) },
    Port<Int, Int>("valve", Access.Set, withinMillis = 1_000) { target.hit(Access.Set, it) },
    Port<Int, Int>("pay", Access.Update, withinMillis = 1_000, keyForMillis = 60_000) { target.hit(Access.Update, it) },
    Port<Int, Int>("fire", Access.Update, withinMillis = 1_000) { target.hit(Access.Update, it) },
    Port<Int, Int>("ask", Access.Update, withinMillis = 1_000, lookup = { c -> if (target.effects.isEmpty()) NotDone("never came") else Done(target.value) }) { target.hit(Access.Update, it) },
    Port<Int, Int>("short", Access.Update, withinMillis = 1_000, keyForMillis = 299) { target.hit(Access.Update, it) },
)

private object Desk : Module("desk") {
    private val outcomes = cell<String, List<Outcome<Int>>>("outcomes", emptyList())
    private val ticks = cell<String, Int>("ticks", 0, Merge.Sum)
    private val order = cell<String, List<Int>>("order", emptyList())
    var bug = ""

    val send = step<Order, Unit>("send") {
        val all = ports.map { calls(it) { answered } }
        decide { all[it.port].call(it.value, about = it.about, key = if (it.port in listOf(2, 5) && it.about != "") "key-${it.about}" else null, to = it.to) }
    }
    val answered: Step<Answer<String, Int>, Unit> = step("answered") {
        val o = update(outcomes) { it.about }
        val all = update(order) { "all" }
        decide { if (bug == "error") error("bug in the follow-up"); if (bug == "todo") TODO(); if (bug == "refusal") refuse("a follow-up cannot"); o.value += it.outcome; all.value += it.about.length }
    }
    val wake = step<String, Unit>("wake") { val again = later { tick }; decide { again(it, afterMillis = 500) } }
    val tick: Step<String, Unit> = step("tick") { val t = merge(ticks) { it }; decide { t += 1 } }
    val outcome = step<String, List<Outcome<Int>>>("outcome") { val o = read(outcomes) { it }; decide { o.value } }
    val ticked = step<String, Int>("ticked") { val t = read(ticks) { it }; decide { t.value } }
    val sequence = step<Unit, List<Int>>("sequence") { val o = read(order) { "all" }; decide { o.value } }
}

class CallTest {
    private val names = listOf("read", "set", "keyed", "bare", "bare with lookup", "short key")

    @BeforeTest fun clear() { target.effects.clear(); target.value = 0; target.attempts = 0; target.plan = { "ok" }; target.trace = null; Desk.bug = "" }
    private fun World.desk() = ball(Desk).also { target.trace = trace }

    private fun outcome(b: Ball) = (b.run(Desk.outcome, "x") as Accepted).value.map { it.javaClass.simpleName }

    /** For each port: what the program hears, and how often the effect happened. */
    @Test fun `outcomes without a crash`() {
        val expected = mapOf<(Int) -> String, List<String>>(
            { _: Int -> "ok" } to listOf("Done 0", "Done 1", "Done 1", "Done 1", "Done 1", "Done 1"),
            { _: Int -> "no" } to listOf("NotDone 0", "NotDone 0", "NotDone 0", "NotDone 0", "NotDone 0", "NotDone 0"),
            { a: Int -> if (a < 3) "busy" else "ok" } to listOf("Done 0", "Done 1", "Done 1", "Done 1", "Done 1", "Done 1"),
            { _: Int -> "busy" } to listOf("NotDone 0", "NotDone 0", "NotDone 0", "NotDone 0", "NotDone 0", "NotDone 0"),
            { a: Int -> if (a < 2) "silent" else "ok" } to listOf("Done 0", "Done 2", "Done 1", "Unknown 1", "Done 1", "Done 1"),
            { _: Int -> "silent" } to listOf("NotDone 0", "Unknown n", "Unknown 1", "Unknown 1", "Done 1", "Unknown 1"),
            { _: Int -> "lost" } to listOf("NotDone 0", "Unknown 0", "Unknown 0", "Unknown 0", "NotDone 0", "Unknown 0"),
            { _: Int -> "todo" } to listOf("NotDone 0", "Unknown n", "Unknown 1", "Unknown 1", "Done 1", "Unknown 1"),
            { a: Int -> if (a < 2) "lost" else "no" } to listOf("NotDone 0", "Unknown 0", "NotDone 0", "Unknown 0", "NotDone 0", "NotDone 0"),
            { a: Int -> if (a < 2) "lost" else "busy" } to listOf("NotDone 0", "Unknown 0", "Unknown 0", "Unknown 0", "NotDone 0", "Unknown 0"),
        )
        for ((plan, rows) in expected) for ((port, row) in rows.withIndex()) {
            clear(); target.plan = plan
            val w = World(); val b = w.desk()
            b.run(Desk.send, Order(port, "x", 7)); w.settle()
            val n = target.effects.size
            assertEquals(row, "${outcome(b).single()} ${if (row.endsWith("n") && n > 1) "n" else n}", "${names[port]} after ${plan(1)}, ${plan(2)}")
            Traces.keep("calls", b.manifest, w.trace)
        }
    }

    @Test fun `every crash ends in one honest outcome`() {
        for (plan in listOf<(Int) -> String>({ "ok" }, { "no" }, { if (it < 2) "silent" else "ok" }, { "lost" }, { if (it < 3) "busy" else "ok" })) for (port in ports.indices) {
            World.everyCrash({ w ->
                clear(); target.plan = plan
                val b = w.desk()
                b.run(Desk.send, Order(port, "x", 7), Once("1")); w.settle()
            }) { w ->
                val b = w.desk()
                b.run(Desk.send, Order(port, "x", 7), Once("1")); w.settle()
                val said = outcome(b).single()
                val n = target.effects.size
                val where = "${names[port]}: $said, $n effects"
                if (said == "NotDone") assertEquals(0, n, where)
                if (said == "Done" && port != 0) assertTrue(n > 0, where)
                if (port >= 2) assertTrue(n <= 1, where)
                assertEquals(emptyList(), w.faults)
                Traces.keep("calls", b.manifest, w.trace)
            }
        }
    }

    @Test fun `a bare call that was not sent before the crash is sent after it`() {
        val w = World(crashAt = 1, crashAfterWrite = true)
        assertFails { w.desk().run(Desk.send, Order(3, "x", 7)) }
        val b = w.desk(); w.settle()
        assertEquals(listOf("Done") to 1, outcome(b) to target.effects.size)
        Traces.keep("calls", b.manifest, w.trace)

        val m = One(Port("p", Access.Update) { Done(1) }) // its calls have a key, and the target does not look for one
        val v = World(); v.ball(m).run(m.call, 1); v.pass(1)
        v.ball(m).let { v.settle(); assertEquals(listOf("Done"), m.get(it, 1)); Traces.keep("no-key", it.manifest, v.trace) }
    }

    @Test fun `a key that has expired, or is missing, does not repeat a call`() {
        val w = World(crashAt = 2)
        target.plan = { "silent" }
        w.desk().run(Desk.send, Order(5, "x", 7))
        runCatching { w.settle() }
        val before = target.effects.size
        w.pass(400)
        target.effects.clear() // the target has forgotten the key
        val b = w.desk(); w.settle()
        assertEquals(listOf("Unknown") to 1, outcome(b) to before + target.effects.size)

        for ((about, attempts) in listOf("" to 1, "y" to 2)) { // the second attempt is after 100 ms, a third would be after 300
            clear(); target.plan = { "silent" }
            b.run(Desk.send, Order(5, about, 7)); w.settle()
            assertEquals(attempts, target.attempts)
        }
        Traces.keep("calls", b.manifest, w.trace)
    }

    /** A target that needs [delay] for a request, knows a key for 300 ms after the call was made, and counts its effects. */
    private class Slow(private val w: World, private val delay: (attempt: Int) -> Long) {
        val arrivals = ArrayList<Pair<Long, Long>>() // of each attempt, and when it was sent
        private val since = w.now()
        fun hit(c: Call<Int>): Outcome<Int> { arrivals += w.now() + delay(c.attempt) to w.now(); return Unknown("timeout") }
        val effects get() = arrivals.map { it.first - since }.sorted().let { at -> minOf(1, at.count { it <= 300 }) + at.count { it > 300 } }
    }

    @Test fun `a repeat that could arrive after the key is forgotten is not sent`() {
        for ((linger, attempts) in listOf(150L to 2, 200L to 2, 201L to 1)) { // the second attempt is after 100 ms
            val w = World(); val target = Slow(w) { if (it == 1) 0 else linger }
            val m = One(Port("p", Access.Update, withinMillis = 1_000, keyForMillis = 300, lingerMillis = linger, send = target::hit))
            val b = w.ball(m); b.run(m.call, 1); w.settle()
            assertEquals(listOf("Unknown") to attempts, m.get(b, 1) to target.arrivals.size, "linger $linger")
            assertEquals(1, target.effects, "linger $linger")
            Traces.keep("within-$linger", b.manifest, w.trace)
        }
    }

    @Test fun `a refusal covers the attempts that were sent in time, however long it takes`() {
        val w = World()
        val m = One(Port("p", Access.Update, withinMillis = 1_000, keyForMillis = 300) { c -> if (c.attempt == 1) Unknown("timeout") else { w.pass(250); NotDone("no") } })
        val b = w.ball(m); b.run(m.call, 1); w.settle()
        assertEquals(listOf("NotDone"), m.get(b, 1))
        Traces.keep("slow-answer", b.manifest, w.trace)
    }

    /** The computer has no clock that goes on without power, so after a start its time is earlier than that of the call. */
    @Test fun `no key counts after a crash that stopped the clock`() {
        for (again in listOf(false, true)) {
            val w = World()
            w.desk().run(Desk.send, Order(2, "x", 7)) // and nobody knows whether it was sent
            w.pass(-500_000)
            if (again) { w.desk(); w.pass(500_500) } // another start, when the clock seems right again
            val b = w.desk(); w.settle()
            assertEquals(listOf("Unknown") to 0, outcome(b) to target.attempts)
            Traces.keep("calls", b.manifest, w.trace)
        }
    }

    @Test fun `calls with one target leave in commit order, others do not wait`() {
        target.plan = { if (target.attempts == 1 || target.attempts == 3) "lost" else "ok" }
        val w = World(); val b = w.desk()
        for (i in 1..4) b.run(Desk.send, Order(1, "x".repeat(i), i, to = "v1"))
        b.run(Desk.send, Order(1, "x".repeat(9), 9, to = "v2"))
        w.settle()
        val order = (b.run(Desk.sequence, Unit) as Accepted).value
        assertEquals(listOf(1, 2, 3, 4), order.filter { it != 9 })
        assertTrue(order.indexOf(9) < 4, "$order")
        assertEquals(listOf(1, 2, 3, 4), target.effects.map { it.second }.filter { it != 9 })
        Traces.keep("calls", b.manifest, w.trace)
    }

    /** The first attempt gets no answer and arrives late, after a newer value could have been sent. */
    @Test fun `the next call waits for an attempt that may still arrive`() {
        for (crashAt in listOf(0, 1, 2, 3, 4)) {
            var value = 0; var attempts = 0
            val arriving = ArrayList<Pair<Long, Int>>()
            var clock = { 0L }
            fun arrive() { arriving.removeAll { (at, v) -> (at <= clock()).also { if (it) value = v } } }
            val slow = Port<Int, Unit>("slow", Access.Set, withinMillis = 5_000, lingerMillis = 500) { c ->
                arrive()
                if (++attempts == 1) { arriving += clock() + 400 to c.request; Unknown("timeout") } else { value = c.request; Done(Unit) }
            }
            val m = object : Module("m") {
                private val ends = cell<Int, Int>("ends", 0, Merge.Sum)
                val put = step<Int, Unit>("put") { val c = calls(slow) { ended }; decide { c.call(it, about = it, to = "display") } }
                val ended: Step<Answer<Int, Unit>, Unit> = step("ended") { merge(ends, { it.about }) { 1 } }
                val of = query("of", ends)
            }
            val w = World(crashAt); clock = w::now
            runCatching { val b = w.ball(m); b.run(m.put, 7, Once("7")); b.run(m.put, 8, Once("8")); w.settle() }
            val b = w.ball(m); b.run(m.put, 7, Once("7")); b.run(m.put, 8, Once("8")); w.settle()
            w.pass(1_000); arrive()
            assertEquals(8, value, "crash at write $crashAt")
            assertEquals(listOf(Accepted(1), Accepted(1)), listOf(b.run(m.of, 7), b.run(m.of, 8)))
            Traces.keep("linger", b.manifest, w.trace)
        }
    }

    @Test fun `linger counts from when an attempt was sent, not from when it was given up`() {
        val w = World(); val sent = ArrayList<Long>()
        val m = One(Port("p", Access.Update, lingerMillis = 500) { sent += w.now(); w.pass(400); Unknown("timeout") })
        val b = w.ball(m); b.run(m.call, 1); b.run(m.call, 2); w.settle()
        assertEquals(500, sent[1] - sent[0])
        Traces.keep("linger-sent", b.manifest, w.trace)
    }

    @Test fun `a refusal that does not cover an earlier attempt counts as silence`() {
        val w = World(); val sent = ArrayList<Long>()
        val m = One(Port("p", Access.Set, lingerMillis = 500) { c -> sent += w.now(); if (c.attempt == 1) Unknown("timeout") else NotDone("no") })
        val b = w.ball(m); b.run(m.call, 1); b.run(m.call, 2); w.settle()
        assertEquals(listOf("Unknown"), m.get(b, 1))
        assertEquals(500, sent[2] - sent[1])
        Traces.keep("uncovered", b.manifest, w.trace)
    }

    @Test fun `a refusal covers earlier attempts only while the target knows the key`() {
        target.plan = { if (it == 1) "silent" else "no" }
        val w = World(); val b = w.desk()
        target.effects.clear()
        b.run(Desk.send, Order(2, "x", 7)); w.settle()
        assertEquals(listOf("Done"), outcome(b), "the target finds the key before it refuses")
        clear(); target.plan = { if (it == 1) "silent" else "no" }
        val v = World(); val c = v.desk()
        c.run(Desk.send, Order(1, "x", 7)); v.settle()
        assertEquals(listOf("Unknown") to 1, outcome(c) to target.effects.size)
        for (each in listOf(w, v)) Traces.keep("calls", b.manifest, each.trace)
    }

    @Test fun `a faulty follow-up keeps the outcome and runs at the next start`() {
        for (bug in listOf("todo", "refusal", "error")) {
            clear(); Desk.bug = bug
            val w = World()
            w.desk().run(Desk.send, Order(3, "x", 7)); w.settle()
            assertEquals(1, w.faults.size, "$bug: ${w.faults}")
            Desk.bug = ""
            val b = w.desk(); w.settle()
            assertEquals(listOf("Done") to 1, outcome(b) to target.effects.size, bug)
            Traces.keep("calls", b.manifest, w.trace)
        }
        clear(); Desk.bug = "error"
        val w = World(); val b = w.desk()
        b.run(Desk.send, Order(1, "x", 7, to = "v")); w.settle()
        assertEquals(1, w.faults.size)
        b.run(Desk.send, Order(1, "xx", 8, to = "v")); w.settle()
        assertEquals(listOf(7, 8), target.effects.map { it.second }, "the fault does not block the target")
        val still = w.desk(); w.settle()
        still.run(Desk.send, Order(1, "xxx", 9, to = "v")); w.settle()
        assertEquals(listOf(7, 8, 9), target.effects.map { it.second }, "nor after a restart")
        assertEquals(emptyList(), outcome(still))
        Desk.bug = ""
        val fixed = w.desk(); w.settle()
        assertEquals(listOf("Done"), outcome(fixed))
        assertEquals(3, target.effects.size)
        Traces.keep("calls", fixed.manifest, w.trace)
    }

    /** A program with one port and one lane. */
    private class One(val port: Port<Int, Int>) : Module("one") {
        private val outcomes = cell<Int, List<Outcome<Int>>>("outcomes", emptyList())
        val call = step<Int, Unit>("call") { val p = calls(port) { ended }; decide { p.call(it, about = it, key = "$it", to = "t") } }
        val ended: Step<Answer<Int, Int>, Unit> = step("ended") { val o = update(outcomes) { it.about }; decide { o.value += it.outcome } }
        val of = query("of", outcomes)
    }
    private fun One.get(b: Ball, i: Int) = (b.run(of, i) as Accepted).value.map { if (it is Done) "Done" else it.toString().substringBefore("(") }
    private fun await(what: () -> Boolean) { val end = System.nanoTime() + 5_000_000_000; while (!what()) { check(System.nanoTime() < end) { "it takes too long" }; Thread.sleep(2) } }

    @Test fun `the deadline ends a call while its attempt still runs, and the answer comes too late`() {
        val hold = CountDownLatch(1); val sent = CopyOnWriteArrayList<Pair<Int, Long>>(); val faults = CopyOnWriteArrayList<String>()
        fun now() = System.nanoTime() / 1_000_000
        val m = One(Port("slow", Access.Update, withinMillis = 300, lingerMillis = 450) { c -> sent += c.request to now(); if (c.request == 1) hold.await(); Done(c.request) })
        Ball(m, onFault = { where, e -> faults += "$where: $e" }).use { b ->
            b.run(m.call, 1)
            await { m.get(b, 1).isNotEmpty() }
            b.run(m.call, 2)
            await { m.get(b, 2).isNotEmpty() }
            assertEquals(listOf(1, 2), sent.map { it.first })
            assertTrue(sent[1].second >= sent[0].second + 440, "the next call waits for the attempt that may still arrive")
            hold.countDown(); Thread.sleep(50)
            assertEquals(listOf("Unknown") to listOf("Done"), m.get(b, 1) to m.get(b, 2))
            assertEquals(emptyList(), faults.toList())
        }
    }

    @Test fun `the effect counts also if the answer comes after the deadline, while the target is being asked`() {
        val m = One(Port("p", Access.Update, withinMillis = 100, lookup = { asked.countDown(); Thread.sleep(200); Unknown("no idea") }) { asked.await(); Done(1) })
        Ball(m).use { b -> b.run(m.call, 1); await { m.get(b, 1).isNotEmpty() }; Thread.sleep(250); assertEquals(listOf("Done"), m.get(b, 1)) }
    }
    private val asked = CountDownLatch(1)

    @Test fun `attempts are spaced out`() {
        val m = One(Port("p", Access.Set, withinMillis = 1_000) { NotDone("busy", retry = true) })
        val w = World(); val b = w.ball(m); val start = w.now()
        b.run(m.call, 1); w.settle()
        assertEquals(listOf("NotDone"), m.get(b, 1))
        assertEquals(listOf(0, 100, 300, 700).mapIndexed { i, after -> """${i + 1},"time":${start + after}}""" }, w.trace.filter { "send" in it }.map { it.substringAfter("attempt\":") })
        Traces.keep("busy", b.manifest, w.trace)
    }

    @Test fun `an outcome that is kept does not change`() {
        val hold = CountDownLatch(1); val seen = CopyOnWriteArrayList<Outcome<Int>>()
        val slow = Port<Int, Int>("slow", Access.Update, withinMillis = 100) { hold.await(); Done(1) }
        val m = object : Module("m") {
            val call = step<Unit, Unit>("call") { val p = calls(slow) { ended }; decide { p.call(1, about = 1) } }
            val ended: Step<Answer<Int, Int>, Unit> = step("ended") { decide { seen += it.outcome; error("bug") } }
        }
        Ball(m, onFault = { _, _ -> }).use { b ->
            b.run(m.call, Unit)
            await { seen.isNotEmpty() }
            hold.countDown(); Thread.sleep(50)
            assertEquals(listOf<Outcome<Int>>(Unknown("no answer in time")), seen.toList())
        }
    }

    /** The write of the mark takes until after the deadline, so the timer finds no attempt that it could end. */
    @Test fun `a deadline that passes while the mark is written is not lost`() {
        val sent = AtomicInteger()
        val slowDisk = object : Store by Store.None { override fun commit(changes: List<Change>, everything: () -> Sequence<Change>) = Thread.sleep(80) }
        val m = One(Port("hangs", Access.Update, withinMillis = 120) { sent.incrementAndGet(); Thread.sleep(60_000); Done(1) })
        Ball(m, store = slowDisk).use { b ->
            b.run(m.call, 1)
            await { m.get(b, 1).isNotEmpty() }
            assertEquals(if (sent.get() == 0) listOf("NotDone") else listOf("Unknown"), m.get(b, 1))
        }
    }

    @Test fun `a call and its key may last for ever`() {
        val attempts = AtomicInteger()
        val m = One(Port("p", Access.Update, withinMillis = Long.MAX_VALUE, keyForMillis = Long.MAX_VALUE) { if (attempts.incrementAndGet() == 1) Unknown("timeout") else Done(1) })
        val b = Ball(m)
        b.run(m.call, 1)
        await { m.get(b, 1).isNotEmpty() }
        assertEquals(listOf("Done"), m.get(b, 1))
    }

    @Test fun `an attempt that lingers holds up its own target only`() {
        val sent = ArrayList<String>()
        val p = Port<String, Unit>("p", Access.Set, withinMillis = 1_000, lingerMillis = 10_000) { c -> sent += c.request; if (c.request == "a1") Unknown("timeout") else Done(Unit) }
        val m = object : Module("m") {
            val put = step<String, Unit>("put") { val c = calls(p) { ended }; decide { c.call(it, about = now, to = it.take(1)) } }
            private val waited = cell<Int, List<Long>>("waited", emptyList())
            val ended: Step<Answer<Long, Unit>, Unit> = step("ended") { val w = update(waited) { 0 }; decide { w.value += now - it.about } }
            val waits = query("waits", waited)
        }
        val w = World(); val b = w.ball(m)
        for (to in listOf("a1", "a2", "b1", "b2")) b.run(m.put, to)
        w.settle()
        assertEquals(listOf("b1", "b2"), sent.filter { it.startsWith("b") })
        assertEquals(2, (b.run(m.waits, 0) as Accepted).value.count { it == 0L }, "nothing holds up target b")
        assertFalse("a2" in sent, "its deadline passed while the first attempt could still arrive")
        Traces.keep("lanes", b.manifest, w.trace)
    }

    @Test fun `after a restart, a call waits for an earlier attempt only if it names a target`() {
        val at = HashMap<String, Long>(); val w = World()
        val p = Port<String, Unit>("p", Access.Set, lingerMillis = 10_000) { c -> at[c.request] = w.now(); Done(Unit) }
        val free = Port<String, Unit>("free", Access.Merge, repeats = true, lingerMillis = 10_000, send = p.send)
        val m = object : Module("m") {
            val put = step<Unit, Unit>("put") { val a = calls(p) { ended }; val b = calls(free) { ended }; decide { a.call("set", about = 0); b.call("free", about = 0) } }
            val ended: Step<Answer<Int, Unit>, Unit> = step("ended") { decide { } }
        }
        w.ball(m).run(m.put, Unit)
        val start = w.now()
        val b = w.ball(m); w.settle()
        assertEquals<Map<String, Long>>(mapOf("free" to start, "set" to start + 10_000), at)
        val again = w.now()
        w.ball(m).run(m.put, Unit); w.settle()
        assertEquals<Map<String, Long>>(mapOf("free" to again, "set" to again + 10_000), at, "also if the call before the restart has ended")
        Traces.keep("restart", b.manifest, w.trace)
    }

    @Test fun `a Ball does not start without the port or the step of an open call`() {
        val w = World(); val old = One(Port("old", Access.Read) { Done(1) })
        w.ball(old).run(old.call, 1)
        val renamed = object : Module("one") {
            init { step<Int, Unit>("call") { val p = calls(old.port) { end }; decide { p.call(it, about = it) } } }
            private val end: Step<Answer<Int, Int>, Unit> = step("end") { decide { } }
        }
        for ((m, what) in listOf(renamed to "continues with one.ended", One(Port("new", Access.Read) { Done(1) }) to "uses the port old")) {
            val said = assertFailsWith<IllegalStateException> { w.ball(m) }.message!!
            assertTrue("B10: " in said && what in said, said)
        }
        w.ball(old).let { b -> w.settle(); assertEquals(listOf("Done"), old.get(b, 1)); Traces.keep("renamed", b.manifest, w.trace) }
    }

    @Test fun `a Ball that does not start makes no calls`() {
        val sent = ArrayList<Int>()
        class Two(ports: List<Port<Int, Int>>) : Module("two") {
            val call = step<Unit, Unit>("call") { val all = ports.map { calls(it) { ended } }; decide { for (p in all) p.call(1, about = 1) } }
            val ended: Step<Answer<Int, Int>, Unit> = step("ended") { decide { } }
        }
        val ports = listOf("a", "b").map { Port<Int, Int>(it, Access.Read) { c -> sent += c.request; Done(1) } }
        val w = World(); val m = Two(ports)
        w.ball(m).run(m.call, Unit)
        assertFailsWith<IllegalStateException> { w.ball(Two(ports.take(1))) }
        w.settle()
        assertEquals(emptyList(), sent)
        val b = w.ball(m); w.settle()
        assertEquals(listOf(1, 1), sent)
        Traces.keep("two", b.manifest, w.trace)
    }

    @Test fun `a timer does not run early when the clock is set back`() {
        val clock = object : Time { var now = 1_000L; val due = ArrayDeque<() -> Unit>(); override fun now() = now; override fun after(millis: Long, run: () -> Unit) { due += run } }
        val ready = ArrayDeque<Runnable>(); val ran = ArrayList<Long>()
        val m = object : Module("m") {
            private val ring = step<Unit, Unit>("ring") { decide { ran += now } }
            val set = step<Unit, Unit>("set") { val l = later(ring); decide { l(Unit, 500) } }
        }
        Ball(m, time = clock, executor = { ready += it }).run(m.set, Unit)
        for (time in listOf(900L, 1_499L, 1_500L)) { clock.now = time; clock.due.removeFirst()(); while (ready.isNotEmpty()) ready.removeFirst().run() }
        assertEquals(listOf(1_500L), ran)
        assertEquals(0, clock.due.size)
    }

    /** The clock looks again after 20 ms here, and after a minute in a program. */
    @Test fun `a timer rings when the clock of the computer is set forward`() {
        val rang = CountDownLatch(1)
        val m = object : Module("m") {
            private val ring = step<Unit, Unit>("ring") { decide { rang.countDown() } }
            val set = step<Unit, Unit>("set") { val l = later(ring); decide { l(Unit, 3_600_000) } }
        }
        val clock = object : Time {
            val real = Time.System(20); @Volatile var ahead = 0L
            override fun now() = real.now() + ahead
            override fun after(millis: Long, run: () -> Unit) = real.after(millis, run)
        }
        Ball(m, time = clock).use { b ->
            b.run(m.set, Unit)
            assertFalse(rang.await(100, java.util.concurrent.TimeUnit.MILLISECONDS))
            clock.ahead = 3_600_000
            assertTrue(rang.await(5, java.util.concurrent.TimeUnit.SECONDS))
        }
        clock.real.close()
    }

    @Test fun `the clock does not keep the request of a call that has ended`() {
        class Mail(val text: ByteArray) : java.io.Serializable
        val clock = object : Time {
            val due = ArrayDeque<() -> Unit>()
            override fun now() = 1_000L
            override fun after(millis: Long, run: () -> Unit) { due += run }
        }
        val ready = ArrayDeque<Runnable>()
        lateinit var sent: java.lang.ref.WeakReference<Mail>
        val port = Port<Mail, Unit>("mail", Access.Merge, repeats = true, withinMillis = 86_400_000) {
            sent = java.lang.ref.WeakReference(it.request)
            Done(Unit)
        }
        val m = object : Module("m") {
            private val ended: Step<Answer<Int, Unit>, Unit> = step("ended") { decide { } }
            val send = step<Int, Unit>("send") { val p = calls(port) { ended }; decide { p.call(Mail(ByteArray(it)), about = 1) } }
        }
        Ball(m, time = clock, executor = { ready += it }).run(m.send, 10_000)
        while (ready.isNotEmpty()) ready.removeFirst().run()
        await { System.gc(); sent.get() == null }
        clock.due.removeFirst()()
        assertEquals(0, clock.due.size, "nor the call, once the clock has looked again")
    }

    @Test fun `a Ball that was closed, or has stopped, makes no calls`() {
        val sent = ArrayList<Int>(); val ready = ArrayDeque<Runnable>(); var fail = false
        val m = One(Port("p", Access.Set) { sent += it.request; Done(1) }); val w = World()
        val old = Ball(m, store = w, time = w, executor = { ready += it })
        old.run(m.call, 1); old.close()
        val b = w.ball(m); b.run(m.call, 2)
        while (ready.isNotEmpty()) ready.removeFirst().run()
        w.settle()
        assertEquals(listOf(1, 2), sent, "only the new one does")
        Traces.keep("closed", b.manifest, w.trace)

        val full = object : Store by Store.None {
            override fun commit(changes: List<Change>, everything: () -> Sequence<Change>) { if (fail) throw java.io.IOException("full") }
        }
        val stops = Ball(m, store = full, executor = { ready += it }, onFault = { _, _ -> })
        stops.run(m.call, 3); fail = true
        assertFailsWith<IllegalStateException> { stops.run(m.call, 4) }
        while (ready.isNotEmpty()) ready.removeFirst().run()
        assertEquals(listOf(1, 2), sent)

        lateinit var closes: Ball; var asked = 0
        val n = One(Port("p", Access.Update, lookup = { asked++; NotDone("no") }) { closes.close(); Unknown("timeout") })
        closes = Ball(n, executor = { ready += it }); closes.run(n.call, 1)
        while (ready.isNotEmpty()) ready.removeFirst().run()
        assertEquals(0, asked, "nor does it ask about one")
    }

    @Test fun `a store that fails in a follow-up is reported`() {
        var fail = false; val faults = CopyOnWriteArrayList<String>()
        val m = One(Port("p", Access.Read) { fail = true; Done(1) })
        val b = Ball(m, onFault = { where, e -> faults += "$where: ${e.message}" }, store = object : Store by Store.None {
            override fun commit(changes: List<Change>, everything: () -> Sequence<Change>) { if (fail) throw java.io.IOException("full") }
        })
        b.run(m.call, 1)
        await { faults.isNotEmpty() }
        assertEquals(listOf("store: full"), faults.toList())
        assertFailsWith<IllegalStateException> { b.run(m.call, 2) }
    }

    /** The first calls end while the last ones are still being started. */
    @Test fun `many open calls go on after a restart`() {
        val calls = 3_000
        val m = object : Module("m") {
            private val ends = cell<Int, Int>("ends", 0, Merge.Sum)
            private val p = Port<Int, Unit>("p", Access.Set) { Done(Unit) }
            val put = step<Int, Unit>("put") { val c = calls(p) { ended }; decide { c.call(it, about = it, to = it % 500) } }
            val ended: Step<Answer<Int, Unit>, Unit> = step("ended") { merge(ends, { it.about }) { 1 } }
            val all = step<Unit, List<Int>>("all") { val e = readAll(ends); decide { e.entries.map { it.second }.toList() } }
        }
        repeat(5) {
            val w = World(); val before = w.ball(m)
            for (i in 0 until calls) before.run(m.put, i)
            val lines = java.util.Collections.synchronizedList(ArrayList(w.trace))
            val b = Ball(m, store = w, trace = { lines += it })
            await { (b.run(m.all, Unit) as Accepted).value.size == calls }
            assertEquals(setOf(1), (b.run(m.all, Unit) as Accepted).value.toSet())
            b.close()
            if (it == 0) Traces.keep("many", b.manifest, lines)
        }
    }

    @Test fun `a timer runs once, also across a crash`() {
        val runs = World.everyCrash({ w -> w.desk().run(Desk.wake, "t", Once("t")); w.settle() }) { w ->
            val b = w.desk(); b.run(Desk.wake, "t", Once("t")); w.settle()
            assertEquals(Accepted(1), b.run(Desk.ticked, "t"))
            Traces.keep("calls", b.manifest, w.trace)
        }
        assertEquals(5, runs)
    }

    @Test fun `with too many open calls a step is refused before it begins`() {
        val w = World()
        val b = Ball(Desk, store = w, time = w, executor = w, trace = { w.trace += it }, maxOpenCalls = 2)
        repeat(2) { b.run(Desk.send, Order(1, "x", 1)) }
        assertEquals(Refused(Busy.TooManyOpenCalls), b.run(Desk.send, Order(1, "x", 1), Once("k")))
        w.settle()
        assertEquals(Accepted(Unit), b.run(Desk.send, Order(1, "x", 1), Once("k")))
        Traces.keep("too-many", b.manifest, w.trace)
    }
}
