package bank

import ballarch.Change
import java.io.Serializable
import java.util.TreeMap
import shared.Args
import shared.DAY
import shared.Env
import shared.Request
import shared.Response
import shared.Route
import shared.router

private data class Entry(val account: String, val other: String, val amount: Long, val at: Long) : Serializable
private data class Answer(val input: List<Any>, val status: Int, val body: Any?, val until: Long) : Serializable

fun app(env: Env): (Request) -> Response {
    val balances = HashMap<String, Long>()
    val entries = TreeMap<Long, Entry>()
    val answers = LinkedHashMap<String, Answer>()
    val tables = mapOf("balances" to balances, "entries" to entries, "answers" to answers) as Map<String, MutableMap<Any, Any>>
    var failed = false

    fun commit(vararg changes: Change) {
        check(!failed) { "the store failed" }
        failed = true
        env.store.commit(changes.asList()) { tables.asSequence().flatMap { (name, rows) -> rows.map { Change(name, it.key, it.value) } } + changes }
        failed = false
        for (c in changes) if (c.value == null) tables.getValue(c.cells) -= c.key else tables.getValue(c.cells)[c.key] = c.value!!
    }

    fun transfer(from: String, to: String, amount: Long): Pair<Response, List<Change>> {
        fun no(status: Int, reason: String) = Response(status, reason) to emptyList<Change>()
        if (amount <= 0) return no(400, "amount")
        if (amount > env.threshold) return no(403, "threshold")
        val left = (balances[from] ?: return no(404, from)) - amount
        val there = balances[to] ?: return no(404, to)
        if (left < 0) return no(409, "funds")
        val id = (entries.lastEntry()?.key ?: 0) + 1
        return Response(200, mapOf("id" to id, "left" to left)) to listOf(
            Change("balances", from, left),
            Change("balances", to, if (from == to) there else there + amount),
            Change("entries", id, Entry(from, to, -amount, env.time.now())),
            Change("entries", id + 1, Entry(to, from, amount, env.time.now())),
        )
    }

    fun locked(work: (Args) -> Response) = { args: Args -> synchronized(balances) { work(args) } }
    env.store.load { c -> if (c.value == null) tables.getValue(c.cells) -= c.key else tables.getValue(c.cells)[c.key] = c.value!! }

    return router(listOf(
        Route("POST", "/accounts/{id}", locked {
            val id = it.text("id"); val amount = it.number("amount")
            if (amount < 0) return@locked Response(400, "amount")
            if (id in balances) return@locked Response(409, "exists")
            commit(Change("balances", id, amount))
            Response(200)
        }),
        Route("POST", "/transfers", locked {
            val input = listOf(it.text("from"), it.text("to"), it.number("amount")); val now = env.time.now()
            val old = it.key?.let { key -> answers[key] }?.takeIf { a -> a.until > now }
            if (old != null) return@locked if (old.input == input) Response(old.status, old.body) else Response(422, "key")
            val (response, changes) = transfer(it.text("from"), it.text("to"), it.number("amount"))
            val forget = answers.entries.takeWhile { a -> a.value.until <= now }.map { a -> Change("answers", a.key, null) }
            val keep = listOfNotNull(it.key?.let { key -> Change("answers", key, Answer(input, response.status, response.body, now + DAY)) })
            (changes + forget + keep).let { all -> if (all.isNotEmpty()) commit(*all.toTypedArray()) }
            response
        }),
        Route("GET", "/accounts/{id}", locked { balances[it.text("id")]?.let { b -> Response(200, b) } ?: Response(404) }),
        Route("GET", "/accounts/{id}/history", locked { args ->
            val id = args.text("id")
            if (id !in balances) Response(404) else Response(200, entries.values.filter { it.account == id }.map { mapOf("other" to it.other, "amount" to it.amount, "at" to it.at) })
        }),
    ))
}
