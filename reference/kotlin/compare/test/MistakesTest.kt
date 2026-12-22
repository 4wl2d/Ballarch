import ballarch.Store
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.net.URLClassLoader
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import shared.Mailer

/** One mistake per version, seeded by the build script, and what finds it. */
class MistakesTest {
    /** The checks of a developer who tests with one caller: a transfer, a refusal, and a repeated request. */
    private fun oneCaller(v: Version, repeated: Boolean = true) {
        val bank = Bank(v)
        bank.open("ann", 1_000 + 2 * v.fee); bank.open("bob", 0)
        val statuses = listOf(700L, 301L, 300L).map { bank.send("ann", "bob", it, key = "$it").status }
        assertEquals(listOf(200, 409, 200), statuses)
        if (repeated) assertEquals(200, bank.send("ann", "bob", 700, key = "700").status)
        assertEquals(listOf(0L, 1_000L), listOf(bank.balance("ann"), bank.balance("bob")))
    }

    private fun each(vararg names: String, check: (Version) -> Unit) = names.map { DynamicTest.dynamicTest(it) { check(Version(it)) } }

    @TestFactory fun `the decision is made without the lock, or before the step`() = each("clean-0-nolock", "lean-0-nolock", "clean-0-split", "lean-0-split", "ballarch-0-split") { v ->
        oneCaller(v, repeated = "split" !in v.name)   // the early check of the split versions ignores the key
        val rounds = overdrafts(v, rounds = 20)
        println("$v: $rounds of 20 rounds overdrew")
        assertTrue(rounds > 0)
    }

    @TestFactory fun `an access that is not declared does not compile`() = listOf(
        "ballarch-0" to null,
        "ballarch-0-undeclared" to "unresolved reference 'from'",
        "ballarch-0-read" to "'val' cannot be reassigned",
        "ballarch-0-merge" to "none of the following candidates is applicable",
        "ballarch-1-foreign" to "it is private in",
        "ballarch-0-key" to "unresolved reference 'value'",     // a declared change promises that it depends on no cell
        "ballarch-0-value" to "unresolved reference 'value'",
    ).map { (name, error) -> DynamicTest.dynamicTest(name) {
        val found = compile(File(System.getProperty("composed"), name))
        println("$name: ${found.ifEmpty { "compiles" }}")
        if (error == null) assertEquals("", found) else assertTrue(error in found.lowercase(), found)
    } }

    /** Two payers, each with its own pair of accounts, and how many of them fail because a lock never comes free. */
    private fun deadlocks(v: Version, vararg pairs: Pair<String, String>) = Bank(v, store = SlowStore()).let { bank ->
        for (n in listOf("ann", "bob", "zoe", "fees")) bank.open(n, 5_000)
        bank.send("ann", "fees", 1_000)
        val faults = together(2) { t -> runCatching { repeat(200) { check(bank.send(pairs[t].first, pairs[t].second, 1).status == 200) } }.exceptionOrNull() }
        faults.filterNotNull().onEach { assertTrue("deadlock" in it.message!!, "$it") }.size
    }

    @TestFactory fun `locks in the order of the request deadlock`() = each("clean-0-unsorted", "lean-0-unsorted", "clean-0", "lean-0", "ballarch-0") { v ->
        oneCaller(v)
        assertEquals("unsorted" in v.name, deadlocks(v, "ann" to "bob", "bob" to "ann") > 0)
    }

    @TestFactory fun `F6 a fee account that is locked after the others deadlocks when it pays`() = each("clean-6-late", "lean-6-late", "clean-6", "lean-6", "ballarch-6") { v ->
        oneCaller(v)
        assertEquals("late" in v.name, deadlocks(v, "fees" to "zoe", "zoe" to "bob") > 0)
    }

    @TestFactory fun `without the key a repeated request pays twice`() = each("clean-0-nokey", "lean-0-nokey", "ballarch-0-nokey") { v ->
        oneCaller(v, repeated = false)
        val bank = Bank(v)
        bank.open("ann", 1_000); bank.open("bob", 0)
        repeat(2) { bank.send("ann", "bob", 300, key = "1") }
        assertEquals(600, bank.balance("bob"))
    }

    @TestFactory fun `a module changes the data of another one`() = each("clean-1-foreign", "lean-1-foreign") { v ->
        val bank = Bank(v)
        bank.open("ann", 1_000); bank.open("bob", 0); bank.send("ann", "bob", 300)
        assertEquals(1_300, bank.balance("ann") + bank.balance("bob"))
    }

    @Test fun `a program whose module changes the data of another one does not start`() {
        val error = assertFailsWith<IllegalArgumentException> { Bank(Version("ballarch-1-foreign2")) }
        assertTrue("B7" in error.message!!, error.message)
    }

    @TestFactory fun `a listener that fails does not stop the transfer`() = each("clean-2-faulty", "lean-2-faulty", "ballarch-2-faulty") { v ->
        val bank = Bank(v)
        bank.open("ann", 1_000); bank.open("bob", 0)
        assertEquals(200, bank.send("ann", "bob", 300).status)
        assertEquals(listOf(700L, 300L), listOf(bank.balance("ann"), bank.balance("bob")))
        assertTrue("no points" in bank.faults.single())
    }

    @TestFactory fun `a mail sent inside the decision may be about a transfer that never happened`() = each("clean-4", "lean-4", "ballarch-4", "clean-4-early", "lean-4-early", "ballarch-4-early") { v ->
        oneCaller(v)
        var mails = 0
        val disk = Disk(3)
        val bank = Bank(v, disk, { _, _ -> mails++; true })
        bank.open("ann", 1_000); bank.open("bob", 0)
        assertFailsWith<IllegalStateException> { bank.send("ann", "bob", 300) }
        bank.restart(); disk.pass(60_000)
        assertEquals(1_000, bank.balance("ann"))
        assertEquals(if ("early" in v.name) 1 else 0, mails)
    }

    @TestFactory fun `a mail sent inside the decision holds up other accounts in Ballarch only`() = each("clean-4-early", "lean-4-early", "ballarch-4-early") { v ->
        val sending = AtomicInteger()
        val most = AtomicInteger()
        val slow = Mailer { _, _ -> most.accumulateAndGet(sending.incrementAndGet(), ::maxOf); Thread.sleep(50); sending.decrementAndGet(); true }
        val bank = Bank(v, mailer = slow, store = Store.None)
        for (n in 0 until 16) bank.open("a$n", 1_000)
        together(8) { t -> bank.send("a$t", "a${t + 8}", 1) }
        println("$v: at most $most of 8 mails at the same time")
        assertEquals(v.side == "ballarch", most.get() == 1)
    }

    /** The errors that the Kotlin compiler reports, or nothing if it accepts the sources. */
    private fun compile(sources: File): String {
        val urls = System.getProperty("compiler").split(File.pathSeparator).map { File(it).toURI().toURL() }
        val out = ByteArrayOutputStream()
        URLClassLoader(urls.toTypedArray(), ClassLoader.getPlatformClassLoader()).use { loader ->
            val type = loader.loadClass("org.jetbrains.kotlin.cli.jvm.K2JVMCompiler")
            val exec = type.getMethod("exec", PrintStream::class.java, Array<String>::class.java)
            val target = createTempDirectory().toFile()
            exec.invoke(type.getDeclaredConstructor().newInstance(), PrintStream(out), arrayOf("-no-stdlib", "-no-reflect", "-jvm-target", "21", "-cp", System.getProperty("compile"), "-d", target.path, sources.path))
            target.deleteRecursively()
        }
        return out.toString().lines().filter { "error:" in it }.joinToString("\n") { it.substringAfter("error: ") }
    }
}
