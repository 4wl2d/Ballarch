package ballarch

import java.lang.reflect.Modifier
import java.lang.reflect.ParameterizedType
import java.lang.reflect.Type
import java.lang.reflect.WildcardType
import kotlin.reflect.javaType

/**
 * What a set of modules declares, read from the declarations without running a step. Building it checks the rules that
 * can be checked before the program runs, and throws with the rule and the names if one is broken.
 */
@OptIn(ExperimentalStdlibApi::class)
@Suppress("UNCHECKED_CAST")
class Manifest(private val modules: List<Module>) {
    private val steps = modules.flatMap { it.ownSteps }
    private val byName = steps.associateBy { it.toString() }

    /** What is known about a step with everything it contains. */
    internal class Facts(val step: Step<Any?, Any?>, val touches: Set<Pair<Cells<*, *>, Access>>, val calls: Boolean, val guards: List<Facts>, val reactions: List<Facts>) {
        val onlyReads = !calls && touches.none { it.second.changes }
    }

    private val guards = steps.filter { it.role == Role.Guard }.groupBy { it.host!! }
    private val reactions = steps.filter { it.role == Role.Reaction }.groupBy { it.host!! }
    private val facts = java.util.IdentityHashMap<Step<*, *>, Facts>()
    private val ports = HashMap<String, Port<*, *>>()

    /** The modules that each module names. */
    private val uses: Map<Module, Set<Module>> = modules.associateWith { m ->
        m.ownSteps.flatMap { s -> s.included().map { it.module } + listOfNotNull(s.host?.module) }.toSet() - m
    }

    init {
        val all = modules + Kept // whose names nobody else may use
        for ((what, names) in listOf("modules" to all.map { "$it" }, "kinds of cells" to all.flatMap { it.ownCells }.map { "$it" }, "steps" to steps.map { "$it" })) {
            val twice = names.groupBy { it }.filter { it.value.size > 1 }.keys
            rule("B7", twice.isEmpty()) { "two $what are named ${twice.first()}" }
        }
        for (m in modules) {
            for (u in uses.getValue(m)) rule("B7", u in modules) { "$m uses $u, which is not in this Ball; use a call" }
        }
        acyclic("B7", modules, "modules use each other") { uses.getValue(it) }
        acyclic("B8", steps, "steps contain each other") { it.parts() }
        val asked = HashSet<Step<*, *>>() // these run in the commit that ends their call, even if they only read
        for (s in steps) {
            rule("B2", s.body != null || s.declared.isNotEmpty() && s.types[1].classifier == Unit::class) { "$s has no decide block" }
            for (t in s.slots) when (t) {
                is Touch<*, *, *> -> rule("B7", t.cells.module === s.module) { "$s touches ${t.cells}, which is private to ${t.cells.module}" }
                is ReadAll<*, *, *> -> rule("B7", t.cells.module === s.module) { "$s touches ${t.cells}, which is private to ${t.cells.module}" }
                is Calls<*, *, *, *> -> { followUp(s, t.then); asked += t.then; rule("B6", ports.put(t.port.name, t.port).let { it == null || it === t.port }) { "two ports are named ${t.port.name}" } }
                is Later<*, *> -> { followUp(s, t.then); asked += t.then }
                else -> {}
            }
            facts(s)
        }
        for ((host, all) in guards) for (g in all) rule("B8", facts(g).onlyReads) { "$g may only read and refuse, in front of $host" }
        for ((host, all) in reactions) {
            rule("B8", host in asked || host.whole().any { it.changes() }) { "$host only reads, so nothing can react to it" }
            for (r in all) rule("B8", !guarded(r)) { "$r cannot be refused, but it includes a step with a guard" }
            for (r in all) for (s in r.whole()) rule("B8", s.module === r.module || !s.changes()) { "$r includes $s, which changes another module" }
            for (r in all) for (q in all) if (r !== q) for ((c, a) in facts(r).touches) for ((d, b) in facts(q).touches) {
                rule("B8", c !== d || a.before(b) == Relation.Free) { "$r and $q both touch $c, so their order would matter" }
            }
            for (r in all) for (q in all) if (r !== q) for (p in ports(r) intersect ports(q)) {
                rule("B8", p.access.before(p.access) == Relation.Free) { "$r and $q both call ${p.name}, so their order would matter" }
            }
        }
    }

    private fun rule(id: String, holds: Boolean, text: () -> String) = require(holds) { "$id: ${text()}" }

    private fun followUp(from: Step<*, *>, then: Step<*, *>) {
        rule("B6", then.module === from.module && then in steps) { "$from continues with $then, which is not a step of ${from.module}" }
        rule("B8", !guarded(then)) { "$then is a follow-up and cannot be refused, but it has or includes a guard" }
    }

    private fun guarded(s: Step<*, *>): Boolean = s in guards || s.included().any(::guarded)

    private fun Step<*, *>.parts() = included() + guards[this].orEmpty() + reactions[this].orEmpty()

    private fun ports(s: Step<*, *>): Set<Port<*, *>> =
        s.slots.filterIsInstance<Calls<*, *, *, *>>().map { it.port }.toSet() + s.parts().flatMap(::ports)

    internal fun factsOrNull(s: Step<*, *>): Facts? = facts[s]

    internal fun facts(s: Step<*, *>): Facts = facts[s] ?: run {
        val parts = s.parts().map(::facts)
        val own = s.slots.mapNotNull { t -> when (t) { is Touch<*, *, *> -> t.cells to t.access; is ReadAll<*, *, *> -> t.cells to Access.Read; else -> null } }
        val calls = s.slots.any { it is Calls<*, *, *, *> || it is Later<*, *> } || parts.any { it.calls }
        Facts(s as Step<Any?, Any?>, (own + parts.flatMap { it.touches }).toSet(), calls, guards[s].orEmpty().map(::facts), reactions[s].orEmpty().map(::facts)).also { facts[s] = it }
    }

    internal fun step(name: String): Step<Any?, Any?> = (byName[name] ?: error("B10: an open call continues with $name, which this Ball does not have")) as Step<Any?, Any?>
    internal fun port(name: String): Port<*, *> = ports[name] ?: error("B10: an open call uses the port $name, which this Ball does not have")

    /** The manifest as JSON, for `tools/ballarch.py`. */
    fun json(): String = modules.joinToString(",\n", "{\"modules\":[\n", "\n]}\n") { m ->
        val cells = m.ownCells.map { """{"name":${quote(it)},"key":${quote(shape(it.types[0].javaType))},"value":${quote(shape(it.types[1].javaType))},"default":${json(it.default)},"durable":${it.durable},"merge":${quote(it.merge?.name)},"repeats":${it.merge?.repeats ?: false}}""" }
        val steps = m.ownSteps.map { s ->
            val touches = s.slots.mapNotNull { t -> when (t) {
                is Touch<*, *, *> -> """{"cells":${quote(t.cells)},"access":"${t.access.name.lowercase()}"${if (s.declared.any { it.slot === t }) ",\"from\":\"input\"" else ""}}"""
                is ReadAll<*, *, *> -> """{"cells":${quote(t.cells)},"access":"read","all":${t.group == null}}"""
                else -> null
            } }
            val calls = s.slots.filterIsInstance<Calls<*, *, *, *>>().map { """{"port":${quote(it.port.name)},"access":"${it.port.access.name.lowercase()}","repeats":${it.port.repeats},"keyFor":${it.port.keyForMillis},"linger":${it.port.lingerMillis},"lookup":${it.port.lookup != null},"then":${quote(it.then)}}""" }
            """{"name":${quote(s)},"role":"${s.role.name.lowercase()}","of":${quote(s.host)},"input":${quote(shape(s.types[0].javaType))},"reply":${quote(shape(s.types[1].javaType))},"touches":$touches,"includes":${s.included().map(::quote)},"calls":$calls,"later":${s.slots.filterIsInstance<Later<*, *>>().map { quote(it.then) }}}"""
        }
        """{"name":${quote(m)},"uses":${uses.getValue(m).map { quote(it) }},
 "cells":[${cells.joinToString(",\n          ")}],
 "steps":[${steps.joinToString(",\n          ")}]}"""
    }

    private companion object {
        /** A type with the fields of its classes, so that two manifests differ if a stored value has changed its form. */
        fun shape(t: Type, inside: Set<Type> = emptySet()): String = when (t) {
            is ParameterizedType -> shape(t.rawType, inside) + t.actualTypeArguments.joinToString(",", "<", ">") { shape(it, inside) }
            is WildcardType -> shape(t.upperBounds[0], inside)
            is Class<*> -> if (t.isArray) shape(t.componentType, inside) + "[]" else t.simpleName + when {
                t.isPrimitive || t in inside || t.name.startsWith("java.") || t.name.startsWith("kotlin.") -> ""
                t.isEnum -> t.enumConstants.joinToString(",", "{", "}")
                t.isSealed -> t.permittedSubclasses.joinToString("|", "{", "}") { shape(it, inside + t) }
                else -> generateSequence<Class<*>>(t) { it.superclass }.toList().reversed().flatMap { it.declaredFields.asList() }.filter { !Modifier.isStatic(it.modifiers) }.joinToString(",", "(", ")") { it.name + ":" + shape(it.genericType, inside + t) }
            }
            else -> t.typeName
        }

        /** The step and all that it includes, without guards and reactions. */
        fun Step<*, *>.whole(): List<Step<*, *>> = included().flatMap { it.whole() } + this
        fun Step<*, *>.changes() = slots.any { it is Calls<*, *, *, *> || it is Later<*, *> || it is Touch<*, *, *> && it.access.changes }

        fun Step<*, *>.included(): List<Step<*, *>> = slots.mapNotNull { (it as? Include<*, *, *>)?.step ?: (it as? IncludeEach<*, *, *>)?.step }

        fun <T> acyclic(id: String, all: Iterable<T>, what: String, next: (T) -> Iterable<T>) {
            val done = HashSet<T>(); val path = LinkedHashSet<T>()
            fun visit(t: T) {
                if (t in done) return
                require(path.add(t)) { "$id: $what: ${(path.dropWhile { it != t } + t).joinToString(" -> ")}" }
                next(t).forEach(::visit)
                path -= t; done += t
            }
            all.forEach(::visit)
        }
    }
}

/** One line of a trace: what a run saw and did, in order. The judge in `tools/ballarch.py` replays it. */
internal class Trace(private val step: Step<*, *>, private val epoch: Long = -1, private val key: String? = null) {
    private val events = ArrayList<String>()

    fun see(n: Node, v: Any?) { events += """["see",${quote(n)},${json(v)}]""" }
    fun did(n: Node, op: String, v: Any?) { events += """["$op",${quote(n)},${json(v)}]""" }
    fun seeAll(what: String, all: List<Pair<Node, Any?>>) { events += """["all",${quote(what)},${all.joinToString(",", "{", "}") { quote(it.first) + ":" + json(it.second) }}]""" }
    fun call(id: Any, c: CallRecord, port: Port<*, *>?) {
        events += if (port == null) """["later",$id]""" else """["call",$id,{"port":${quote(port.name)},"access":"${port.access.name.lowercase()}","repeats":${port.repeats},"to":${quote(c.to)},"key":${quote(c.key)}}]"""
    }

    fun mark() = events.size
    fun back(to: Int) { while (events.size > to) events.removeLast() }
    fun end(reply: Reply<Any?>) = when (reply) { is Accepted -> line("reply", reply.value); is Refused -> line("refused", reply.reason) }
    fun fault(e: Throwable) = line("fault", "$e")
    private fun line(kind: String, what: Any?) = """{"step":${quote(step)}${if (epoch >= 0) ",\"at\":${epoch / 2}" else ""}${if (key != null) ",\"key\":${quote(key)}" else ""},"do":[${events.joinToString(",")}],"$kind":${json(what)}}"""
}

internal fun quote(v: Any?): String = if (v == null) "null" else buildString {
    append('"')
    for (c in v.toString()) when { c == '"' || c == '\\' -> append('\\').append(c); c < ' ' -> append("\\u%04x".format(c.code)); else -> append(c) }
    append('"')
}

internal fun json(v: Any?): String = if (v === Unit) "true" else if (v is Long || v is Int || v is Short || v is Byte || v is Boolean) v.toString() else quote(v)
