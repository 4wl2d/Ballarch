package ledger

import ballarch.*
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.*

class LedgerTest {
    private val conformance = File("../../../conformance")
    private fun keep(name: String, manifest: String, trace: List<String>) { // for judge.py
        val dir = File("build/traces").apply { mkdirs() }
        dir.resolve("$name.json").writeText(manifest)
        dir.resolve("$name.1.jsonl").writeText(trace.joinToString("\n", postfix = "\n"))
    }
    private fun rows(name: String) = conformance.resolve(name).readLines().map { l -> l.split(" ").map(String::toInt) }
    private fun Ball.step(r: List<Int>) = when (r[0]) {
        0 -> run(Bank.pay, Pay(r[1], r[2], r[3]))
        1 -> run(Bank.give, To(r[2], r[3]))
        2 -> run(Bank.setLimit, To(r[1], r[3]))
        3 -> run(Bank.look, r[1])
        else -> run(Bank.reset, To(r[1], r[3]))
    }
    private fun row(r: Reply<Any>) = when (r) { is Accepted -> listOf(0, r.value as? Int ?: 0); is Refused -> listOf((r.reason as No).ordinal + 1, 0) }

    @Test fun `the program gives the expected answers and cells`() {
        val w = World(); val b = w.ball(Bank)
        val expected = rows("ledger.out")
        rows("ledger.in").forEachIndexed { i, r -> assertEquals(expected[i], row(b.step(r)), "step $i: $r") }
        b.close()
        keep("ledger", conformance.resolve("ledger.json").readText(), w.trace)
        assertEquals(rows("ledger.end").single(), (w.ball(Bank).run(Bank.cells, Unit) as Accepted).value)
    }

    /** Here the machine chooses the order, so only the judge can tell whether it was right. */
    @Test fun `many threads give a trace for the judge`() {
        val lines = java.util.Collections.synchronizedList(ArrayList<String>())
        val b = Ball(Bank, trace = { lines += it })
        val steps = rows("ledger.in"); val next = AtomicInteger()
        (1..6).map { t -> thread { while (true) { val r = steps.getOrNull(next.getAndIncrement()) ?: break; b.step(r); if (t == 1) b.run(Bank.cells, Unit) } } }.forEach { it.join() }
        b.close()
        keep("ledger-threads", b.manifest.json(), lines)
    }
}
