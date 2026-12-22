import ballarch.Change
import ballarch.Store
import java.lang.management.ManagementFactory
import java.util.Locale.ROOT
import java.util.SplittableRandom
import java.util.concurrent.atomic.AtomicLong
import kotlin.io.path.createTempDirectory

/**
 * Requests per second through the request handler: transfers, each with its own key, or a history [histories] times out of
 * ten. Versions take turns, so that they meet the same load.
 */
private class Case(
    val name: String, val file: Boolean, val callers: Int, val hot: Boolean = false, val histories: Int = 0,
    val versions: List<String?> = listOf("clean-0", "lean-0", "ballarch-0", "script-0"),
)

private val cases = listOf(
    Case("memory, 1 caller", file = false, callers = 1),
    Case("memory, 16 callers", file = false, callers = 16),
    Case("memory, 16 callers, 9 of 10 read a history", file = false, callers = 16, histories = 9, versions = listOf("clean-0", "lean-0", "ballarch-0", null)),
    Case("file, 1 caller", file = true, callers = 1),
    Case("file, 16 callers", file = true, callers = 16),
    Case("file, 16 callers, all pay one account", file = true, callers = 16, hot = true),
    Case("the same, `lean` with an increment lock", file = true, callers = 16, hot = true, versions = listOf(null, "lean-6-credit", "ballarch-6", null)),
    Case("file, 16 callers, all six features", file = true, callers = 16, versions = listOf("clean-6", "lean-6", "ballarch-6", null)),
)

/** Does not write while the accounts are being opened. */
private class Gate(private val store: Store) : Store {
    @Volatile var open = false
    override fun load(each: (Change) -> Unit) = store.load(each)
    override fun commit(changes: List<Change>, everything: () -> Sequence<Change>) { if (open) store.commit(changes, everything) }
    override fun close() = store.close()
}

private const val ACCOUNTS = 1_000
private const val IN_MEMORY = 500_000
private const val FILE_MILLIS = 1_000L

private fun run(case: Case, version: Version): Double {
    val folder = if (case.file) createTempDirectory("bench") else null
    val gate = folder?.let { Gate(version.store(it.resolve("log"))) }
    val bank = Bank(version, store = gate ?: Store.None)
    for (i in 0 until ACCOUNTS) bank.open("a$i", 1_000_000)
    gate?.open = true
    System.gc()
    val done = AtomicLong()
    val start = System.nanoTime()
    together(case.callers) { t ->
        val random = SplittableRandom(t.toLong())
        var i = 0
        while (if (folder == null) i < IN_MEMORY / case.callers else System.nanoTime() - start < FILE_MILLIS * 1_000_000) {
            val from = 1 + random.nextInt(ACCOUNTS - 1)
            val to = if (case.hot) 0 else (from + 1 + random.nextInt(ACCOUNTS - 1)) % ACCOUNTS
            val answer = if (i % 10 < case.histories) bank.call("GET", "/accounts/a$from/history") else bank.send("a$from", "a$to", 1, key = "$t-$i")
            check(answer.status == 200)
            i++
        }
        done.addAndGet(i.toLong())
    }
    val perSecond = done.get() * 1e9 / (System.nanoTime() - start)
    gate?.close(); folder?.toFile()?.deleteRecursively()
    return perSecond
}

/** Arguments: the number of rounds, and `memory` or `file`. */
fun main(args: Array<String>) {
    Thread.setDefaultUncaughtExceptionHandler { _, _ -> }   // mails that are still under way when a run closes its file
    val rounds = args.getOrElse(0) { "7" }.toInt()
    val load = { "%.0f".format(ManagementFactory.getOperatingSystemMXBean().systemLoadAverage) }
    println("| requests per second | clean | lean | ballarch | script | ballarch / clean | ballarch / lean | load |")
    println("| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |")
    for (case in cases.filter { args.getOrElse(1) { "" } in if (it.file) "file" else "memory" }) {
        val versions = case.versions.map { it?.let(::Version) }
        val present = versions.indices.filter { versions[it] != null }
        if (!case.file) repeat(3) { for (v in versions) if (v != null) run(case, v) }
        val before = load()
        val results = List(rounds) { r -> present.indices.map { present[(it + r) % present.size] }.associateWith { run(case, versions[it]!!) } }
        fun median(of: (Map<Int, Double>) -> Double) = results.map(of).sorted()[rounds / 2]
        fun rate(i: Int) = if (i in present) "%,.0f".format(ROOT, median { it.getValue(i) }) else ""
        fun ratio(i: Int) = if (i !in present) "" else results.map { it.getValue(2) / it.getValue(i) }.sorted().let { "%.2f (%.2f to %.2f)".format(ROOT, it[rounds / 2], it.first(), it.last()) }
        println("| ${case.name} | ${(0..3).joinToString(" | ", transform = ::rate)} | ${ratio(0)} | ${ratio(1)} | $before to ${load()} |")
    }
}
