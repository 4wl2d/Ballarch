import ballarch.Store
import kotlin.io.path.createTempDirectory
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import shared.Response

/** The same behavior is asked of every version, through its request handler. */
class BehaviourTest {
    private fun each(from: Int = 0, check: (Version) -> Unit) =
        Version.correct.filter { it.features >= from }.map { DynamicTest.dynamicTest(it.name) { check(it) } }

    @TestFactory fun `a transfer moves money and appears in both histories`() = each { v ->
        val bank = Bank(v)
        assertEquals(listOf(200, 200), listOf(bank.open("ann", 1_000), bank.open("bob", 0)))
        assertEquals(1_000 - 300 - v.fee, (bank.send("ann", "bob", 300).body as Map<*, *>)["left"])
        assertEquals(listOf(700 - v.fee, 300), listOf(bank.balance("ann"), bank.balance("bob")))
        assertEquals("bob" to -300L, bank.history("ann").first())
        assertEquals(listOf<Pair<Any?, Long>>("ann" to 300L), bank.history("bob"))
    }

    @TestFactory fun `refusals have their status and change nothing`() = each { v ->
        val bank = Bank(v)
        bank.open("ann", 20_000); bank.open("bob", 100)
        val answers = listOf(
            bank.send("ann", "bob", 0), bank.send("ann", "bob", -5), bank.send("ann", "bob", 10_001), bank.send("eve", "bob", 1),
            bank.send("ann", "eve", 1), bank.send("bob", "ann", 101), bank.call("POST", "/transfers", "from" to "ann"), bank.call("GET", "/nothing"),
        )
        assertEquals(listOf(400, 400, 403, 404, 404, 409, 400, 404), answers.map { it.status })
        assertEquals(listOf(409, 400), listOf(bank.open("ann", 5), bank.open("cat", -1)))
        assertEquals(listOf(404, 404), listOf("/accounts/eve", "/accounts/eve/history").map { bank.call("GET", it).status })
        assertEquals(listOf(20_000L, 100L), listOf(bank.balance("ann"), bank.balance("bob")))
        assertEquals(emptyList(), bank.history("ann") + bank.history("bob"))
    }

    @TestFactory fun `a transfer to the same account keeps the balance`() = each { v ->
        val bank = Bank(v)
        bank.open("ann", 1_000)
        assertEquals(1_000 - 300 - v.fee, (bank.send("ann", "ann", 300).body as Map<*, *>)["left"])
        assertEquals(1_000 - v.fee, bank.balance("ann"))
        assertEquals(listOf(-300L, 300L), bank.history("ann").filter { it.first == "ann" }.map { it.second })
    }

    @TestFactory fun `a repeated request gets the first answer, also after a restart`() = each { v ->
        val bank = Bank(v)
        bank.open("ann", 1_000); bank.open("bob", 0)
        val sent = bank.send("ann", "bob", 300, key = "1")
        val refused = bank.send("bob", "ann", 500, key = "2")
        bank.send("ann", "bob", 300)
        repeat(2) {
            assertEquals(sent, bank.send("ann", "bob", 300, key = "1"))
            assertEquals(refused, bank.send("bob", "ann", 500, key = "2"))
            assertEquals(422, bank.send("ann", "bob", 301, key = "1").status)
            bank.disk.pass(3_600_000)
            bank.restart()
        }
        assertEquals(listOf(200, 409), listOf(sent.status, refused.status))
        assertEquals(600, bank.balance("bob"))
    }

    @TestFactory fun `callers at the same time cannot overdraw, deadlock or lose money`() = each { v ->
        for (store in listOf({ SlowStore() }, { Store.None })) {
            assertEquals(0, overdrafts(v, rounds = 20, store()))
            val bank = Bank(v, store = store())
            val names = listOf("ann", "bob", "cat")
            for (n in names) bank.open(n, 1_000)
            val sent = together(16) { t -> (0 until 20).count { bank.send(names[(t + it) % 3], names[(t * it + 1) % 3], 7).status == 200 } }.sum()
            assertEquals(3_000 - sent * v.fee, names.sumOf { bank.balance(it) })
            for (n in names) assertEquals(1_000 + bank.history(n).sumOf { it.second }, bank.balance(n))
            assertEquals(1, together(16) { bank.send("ann", "bob", 1, key = "same") }.toSet().size)
            assertEquals(emptyList<String>(), bank.faults)
        }
    }

    @TestFactory fun `a history shows all of a transfer or nothing of it`() = each { v ->
        val bank = Bank(v, store = Store.None)
        bank.open("ann", 1_000_000)
        val entries = 2 + v.fee.toInt()   // of a transfer from ann to ann
        val sizes = together(4) { t ->
            if (t == 0) repeat(500) { bank.send("ann", "ann", 1) }
            if (t == 0) emptyList() else List(2_000) { bank.history("ann").size }
        }.flatten()
        assertTrue(sizes.all { it % entries == 0 }, "${sizes.filter { it % entries != 0 }}")
        assertEquals(500 * entries, bank.history("ann").size)
    }

    @TestFactory fun `everything is in the file`() = each { v ->
        val folder = createTempDirectory()
        val answers = List(2) {
            v.store(folder.resolve("log")).use { store ->
                val bank = Bank(v, store = store)
                bank.open("ann", 1_000); bank.open("bob", 0)
                val sent = bank.send("ann", "bob", 300, key = "1")
                if (v.features >= 3) bank.call("PUT", "/accounts/bob/freeze")
                listOf(sent, bank.send("bob", "ann", 500, key = "2").status, bank.balance("ann"), bank.history("bob"))
            }
        }
        folder.toFile().deleteRecursively()
        assertEquals(answers[0], answers[1])
        assertEquals(if (v.features >= 3) 403 else 409, answers[0][1])
    }

    @TestFactory fun `a crash at any write leaves no half transfer, and the retry does not pay twice`() = each { v ->
        val runs = everyCrash { disk ->
            val bank = Bank(v, disk)
            bank.surely { open("ann", 1_000) }; bank.surely { open("bob", 0) }
            repeat(3) { assertEquals(200, bank.surely { send("ann", "bob", 300, key = "1") }.status) }
            bank.surely { restart() }
            assertEquals(listOf(700 - v.fee, 300L), listOf(bank.balance("ann"), bank.balance("bob")))
            assertEquals(1, bank.history("bob").size)
            assertEquals(-300 - v.fee, bank.history("ann").sumOf { it.second })
        }
        assertTrue(runs >= 6)
    }

    @TestFactory fun `F1 an account sends at most 5000 a day`() = each(1) { v ->
        val bank = Bank(v)
        bank.open("ann", 90_000); bank.open("bob", 0)
        val statuses = listOf(4_000L, 1_001L, 1_000L, 1L).map { bank.send("ann", "bob", it).status }
        assertEquals(listOf(200, 403, 200, 403), statuses)
        bank.disk.pass(86_400_000)
        assertEquals(200, bank.send("ann", "bob", 5_000).status)
        val slow = Bank(v, store = SlowStore())
        slow.open("ann", 90_000); slow.open("bob", 0)
        assertEquals(5, together(16) { slow.send("ann", "bob", 1_000).status }.count { it == 200 })
    }

    @TestFactory fun `F2 a transfer earns a point for each 10`() = each(2) { v ->
        val bank = Bank(v)
        bank.open("ann", 1_000); bank.open("bob", 0)
        bank.send("ann", "bob", 300); bank.send("ann", "bob", 55); bank.send("ann", "bob", 9_999)
        assertEquals(listOf<Any?>(35L, 0L), listOf(bank.get("/accounts/ann/points"), bank.get("/accounts/bob/points")))
    }

    @TestFactory fun `F3 a frozen account neither sends nor receives`() = each(3) { v ->
        val bank = Bank(v)
        bank.open("ann", 1_000); bank.open("bob", 1_000)
        assertEquals(listOf(200, 404), listOf("ann", "eve").map { bank.call("PUT", "/accounts/$it/freeze").status })
        assertEquals(listOf(403, 403), listOf(bank.send("ann", "bob", 1).status, bank.send("bob", "ann", 1).status))
        bank.restart()
        assertEquals(403, bank.send("ann", "bob", 1).status)
        assertEquals(200, bank.call("DELETE", "/accounts/ann/freeze").status)
        assertEquals(200, bank.send("ann", "bob", 1).status)
    }

    @TestFactory fun `F4 one mail per transfer, whatever crashes or stays silent`() = each(4) { v ->
        for (silent in 0..1) everyCrash { disk ->
            val mails = HashSet<String>(); var attempts = 0
            val bank = Bank(v, disk, { mail, key -> mails += "$key ${mail.to}"; if (attempts++ < silent) error("no answer") else true })
            bank.surely { open("ann", 1_000) }; bank.surely { open("bob", 0) }
            val id = (bank.surely { send("ann", "bob", 300, key = "1") }.body as Map<*, *>)["id"]
            disk.pass(60_000)
            if (disk.crashed) bank.restart()
            disk.pass(60_000)
            assertEquals(1, mails.size)
            assertTrue(mails.single().endsWith("ann"))
            assertEquals("SENT", bank.get("/transfers/$id/mail"))
        }
        for ((expected, answer) in listOf("REJECTED" to { false }, "UNKNOWN" to { error("no answer") })) {
            val bank = Bank(v, mailer = { _, _ -> answer() })
            bank.open("ann", 1_000); bank.open("bob", 0)
            val id = (bank.send("ann", "bob", 300).body as Map<*, *>)["id"]
            assertEquals("WAITING", bank.get("/transfers/$id/mail"))
            bank.disk.pass(2 * 86_400_000)
            assertEquals(expected, bank.get("/transfers/$id/mail"))
            assertEquals(700 - v.fee, bank.balance("ann"))
        }
    }

    @TestFactory fun `F5 a statement lists one month and its sum`() = each(5) { v ->
        val bank = Bank(v)
        bank.open("ann", 1_000); bank.open("bob", 1_000)
        bank.send("bob", "ann", 300); bank.send("bob", "ann", 20)
        bank.disk.pass(31 * 86_400_000L)
        bank.send("bob", "ann", 1)
        fun statement(month: String) = (bank.get("/accounts/ann/statement/$month") as Map<*, *>).let { (it["lines"] as List<*>).size to it["sum"] }
        assertEquals(listOf<Pair<Int, Any?>>(2 to 320L, 1 to 1L, 0 to 0L), listOf("2026-12", "2027-01", "2027-02").map(::statement))
        assertEquals(404, bank.call("GET", "/accounts/eve/statement/2026-12").status)
    }

    @TestFactory fun `F6 every transfer pays the fee account`() = each(6) { v ->
        val bank = Bank(v, store = SlowStore())
        for (t in 0 until 16) bank.open("a$t", 11)
        together(16) { t -> repeat(3) { bank.send("a$t", "a${(t + 1) % 16}", 4) } }
        assertEquals(16 * 11, (0 until 16).sumOf { bank.balance("a$it") } + bank.balance("fees"))
        assertEquals(bank.history("fees").sumOf { it.second }, bank.balance("fees"))
        assertTrue(bank.balance("fees") >= 32)
        bank.open("bob", 5)
        assertEquals(listOf(409, 200), listOf(5L, 4L).map { bank.send("bob", "a0", it).status })
        assertEquals(0, bank.balance("bob"))
    }

    @TestFactory fun `F6 the fee account can pay while fees come in`() = each(6) { v ->
        val (left, expected) = payFromFees(v)
        assertEquals(expected, left)
    }

    @TestFactory fun `eight generated modules work together`() = listOf("clean", "lean", "ballarch").map { DynamicTest.dynamicTest(it) {
        val bank = Bank(Version("$it-2-x8"))
        bank.open("ann", 20_000); bank.open("bob", 0)
        assertEquals(listOf(200, 403), listOf(4_000L, 1_001L).map { n -> bank.send("ann", "bob", n).status })
        assertEquals(List(4) { 400L }, listOf(2, 4, 6, 8).map { n -> bank.get("/accounts/ann/points$n") })
    } }

    @TestFactory fun `nothing is reported as a fault`() = each { v ->
        val bank = Bank(v)
        bank.open("ann", 1_000); bank.open("bob", 0); bank.send("ann", "bob", 300); bank.disk.pass(1_000)
        assertEquals(emptyList(), bank.faults)
        assertEquals(Response(200, 300L), bank.call("GET", "/accounts/bob"))
    }
}

/** A client that repeats its request after a crash and a restart. */
private fun <R> Bank.surely(request: Bank.() -> R): R = try { request() } catch (_: IllegalStateException) { restart(); request() }

/** Runs [scenario] with a crash just before and just after each write that it makes, and returns the number of runs. */
private fun everyCrash(scenario: (Disk) -> Unit): Int {
    var runs = 0
    for (write in 1..100) for (after in listOf(false, true)) {
        val disk = Disk(write, after)
        try { scenario(disk) } catch (e: Throwable) { throw AssertionError("crash ${if (after) "after" else "before"} write $write", e) }
        if (!disk.crashed) return runs
        runs++
    }
    error("too many writes")
}

/** How often more than one of 8 simultaneous transfers of the whole balance was accepted. */
fun overdrafts(version: Version, rounds: Int, store: Store = SlowStore()): Int {
    val bank = Bank(version, store = store)
    bank.open("shop", 0)
    return (0 until rounds).count { r ->
        bank.open("a$r", 101)
        together(8) { bank.send("a$r", "shop", 100).status }.count { it == 200 } > 1
    }
}

/** Pays from the fee account while 7 others send to it, and returns its balance and the sum of its history. */
fun payFromFees(version: Version): Pair<Long, Long> {
    val bank = Bank(version, store = SlowStore())
    for (n in 0..7) bank.open("to$n", 1_000)
    repeat(20) { bank.send("to1", "to2", 1) }
    together(8) { t -> repeat(10) { if (t == 0) bank.send("fees", "to0", 1) else bank.send("to$t", "to0", 1) } }
    return bank.balance("fees") to bank.history("fees").sumOf { it.second }
}
