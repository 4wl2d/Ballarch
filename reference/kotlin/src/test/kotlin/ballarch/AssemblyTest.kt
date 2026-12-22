package ballarch

import kotlin.test.*

/** Every rule that is checked before the program runs, broken once. */
class AssemblyTest {
    private open class Host(name: String = "host") : Module(name) {
        val cells = cell<Int, Int>("cells", 0, Merge.Sum)
        val change = step<Int, Int>("change") { val c = update(cells) { it }; decide { c.value += 1; c.value } }
        val look = step<Int, Int>("look") { val c = read(cells) { it }; decide { c.value } }
    }

    private val host = Host()
    private fun broken(rule: String, vararg m: Module) = assertFailsWith<IllegalArgumentException> { Manifest(m.toList()) }.message!!.let { assertTrue(it.startsWith("$rule: "), it) }

    @Test fun `the plain case is accepted`() { Manifest(listOf(host)) }

    @Test fun `cells are private`() {
        broken("B7", host, object : Module("m") { val s = step<Int, Int>("s") { val c = read(host.cells) { it }; decide { c.value } } })
        broken("B7", host, object : Module("m") { val s = step<Int, Int>("s") { val c = readAll(host.cells); decide { c.entries.count() } } })
    }

    @Test fun `a used module must be present`() = broken("B7", object : Module("m") { val s = step<Int, Int>("s") { val c = include(host.look) { it }; decide { c() } } })

    @Test fun `names are unique`() {
        broken("B7", host, Host())
        broken("B7", object : Module("ballarch") {})
        broken("B7", object : Module("a.b") { init { cell<Int, Int>("c", 0) } }, object : Module("a") { init { cell<Int, Int>("b.c", 0) } })
        broken("B7", object : Module("m") { init { cell<Int, Int>("c", 0); cell<Int, Int>("c", 0) } })
        broken("B7", object : Module("m") { init { step<Int, Int>("s") { decide { it } }; step<Int, Int>("s") { decide { it } } } })
    }

    @Test fun `modules do not use each other in a circle`() {
        class M(name: String) : Module(name) { lateinit var other: M; val leaf = step<Int, Int>("leaf") { decide { it } }; fun link() { step<Int, Int>("s") { val o = include(other.leaf) { it }; decide { o() } } } }
        val a = M("a"); val b = M("b"); a.other = b; b.other = a; a.link(); b.link()
        broken("B7", a, b)
    }

    @Test fun `a step has a decision, or only declared changes`() {
        broken("B2", object : Module("m") { init { step<Int, Int>("s") { } } })
        broken("B2", object : Module("m") { val n = cell<Int, Int>("n", 0); init { step<Int, Int>("s") { set(n, { it }) { 1 } } } })
        Manifest(listOf(object : Module("m") { val n = cell<Int, Int>("n", 0); init { step<Int, Unit>("s") { set(n, { it }) { 1 } } } }))
    }

    private sealed interface Shape
    private data class Dot(val at: List<Int>) : Shape
    private abstract class Base { private val hidden = 0L }
    private class Leaf(val dots: Array<Dot>) : Base()
    private data class Tree(val name: String?, val next: Tree?, val shape: Shape, val rule: Relation) : Shape

    @Test fun `the manifest shows the form of stored values`() {
        val json = Manifest(listOf(object : Module("m") { init { cell<Long, Tree?>("trees", null) } })).json()
        assertTrue(""""value":"Tree(name:String,next:Tree,shape:Shape{Dot(at:List<Integer>)|Tree},rule:Relation{Free,Order,Wait})"""" in json, json)
        val leaf = Manifest(listOf(object : Module("m") { init { cell<Long, Leaf?>("leaves", null) } })).json()
        assertTrue(""""value":"Leaf(hidden:long,dots:Dot(at:List<Integer>)[])"""" in leaf, leaf)
    }

    @Test fun `the manifest tells which changes come from the input alone`() {
        val json = Manifest(listOf(object : Module("m") {
            val n = cell<Int, Int>("n", 0)
            init { step<Int, Unit>("s") { set(n, { it }) { 1 }; val c = set(n) { it + 1 }; decide { c to 1 } } }
        })).json()
        assertTrue(""""touches":[{"cells":"m.n","access":"set","from":"input"}, {"cells":"m.n","access":"set"}]""" in json, json)
    }

    @Test fun `a guard only reads`() = broken("B8", host, object : Module("m") { val n = cell<Int, Int>("n", 0); init { guard(host.change) { val c = update(n) { it }; decide { c.value = 1 } } } })

    @Test fun `a reaction includes no step with a guard`() = broken("B8", host, object : Module("m") { init { guard(host.look) { decide { } }; react(host.change) { val l = include(host.look) { it.input }; decide { l() } } } })

    @Test fun `a reaction changes only its own module`() {
        val other = Host("other")
        broken("B8", host, other, object : Module("m") { init { react(host.change) { val c = include(other.change) { it.input }; decide { c() } } } })
        val caller = object : Module("caller") {
            private val end: Step<Unit, Unit> = step("end") { decide { } }
            val call = step<Int, Unit>("call") { val wait = later(end); decide { wait(Unit) } }
        }
        broken("B8", host, caller, object : Module("m") { init { react(host.change) { val c = include(caller.call) { it.input }; decide { c() } } } })
    }

    @Test fun `steps do not contain each other`() = broken("B8", host, object : Module("m") { init { react(host.change) { val c = include(host.change) { it.input }; decide { c() } } } })

    @Test fun `ports have different names`() {
        val ports = List(2) { Port<Int, Int>("p", Access.Read) { Done(1) } }
        broken("B6", object : Module("m") {
            init { step<Int, Unit>("s") { for (p in ports) calls(p) { end }; decide { } } }
            private val end: Step<Answer<Int, Int>, Unit> = step("end") { decide { } }
        })
    }

    @Test fun `a reaction needs a change to react to`() {
        broken("B8", host, object : Module("m") { init { react(host.look) { decide { } } } })
        broken("B8", host, object : Module("m") { private val n = cell<Int, Int>("n", 0, Merge.Sum); init { react(host.look) { merge(n, { it.input }) { 1 } } } })
    }

    @Test fun `two reactions do not depend on their order`() {
        val counts = object : Module("counts") {
            private val n = cell<Int, Int>("n", 0, Merge.Sum)
            init { react(host.change) { val c = merge(n) { it.input }; decide { c += 1 } } }
            val look = query("look", n)
        }
        Manifest(listOf(host, counts))
        broken("B8", host, counts, object : Module("m") { init { react(host.change) { val c = include(counts.look) { it.input }; decide { c() } } } })
    }

    /** Calls to one target leave in order, and two reactions have none. */
    @Test fun `two reactions do not call one target`() {
        class Caller(name: String, port: Port<Int, Int>) : Module(name) {
            private val end: Step<Answer<Int, Int>, Unit> = step("end") { decide { } }
            private val call = step<Int, Unit>("call") { val p = calls(port) { end }; decide { p.call(it, it) } }
            init { react(host.change) { val c = include(call) { it.input }; decide { c() } } }
        }
        for (access in Access.entries) {
            val p = Port<Int, Int>("p", access) { Done(1) }; val q = Port<Int, Int>("q", access) { Done(1) }
            Manifest(listOf(host, Caller("a", p), Caller("b", q)))
            if (access == Access.Read || access == Access.Merge) Manifest(listOf(host, Caller("a", p), Caller("b", p)))
            else broken("B8", host, Caller("a", p), Caller("b", p))
        }
    }

    @Test fun `a follow-up cannot be refused`() {
        val port = Port<Int, Int>("p", Access.Read) { Done(1) }
        class M : Module("m") {
            val inner = step<Int, Int>("inner") { decide { it } }
            val then = step<Answer<Int, Int>, Int>("then") { val i = include(inner) { it.about }; decide { i() } }
            val call = step<Int, Unit>("call") { val p = calls(port) { then }; decide { p.call(it, it) } }
        }
        val m = M()
        Manifest(listOf(m))
        broken("B8", m, object : Module("g") { init { guard(m.then) { decide { } } } })
        broken("B8", m, object : Module("g") { init { guard(m.inner) { decide { } } } })
        broken("B6", m, object : Module("x") { init { step<Int, Unit>("call") { val p = calls(port) { m.then }; decide { p.call(it, it) } } } })
    }

    @Test fun `the declaration of a port makes sense`() { assertFailsWith<IllegalArgumentException> { Port<Int, Int>("p", Access.Update, repeats = true) { Done(1) } } }

    @Test fun `relations follow from seeing and changing`() {
        val rows = Access.entries.map { a -> Access.entries.map { b -> a.before(b).name.first() }.joinToString("") }
        assertEquals(listOf("FOOO", "WOOW", "WOFW", "WOOW"), rows)
    }
}
