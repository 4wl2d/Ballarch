package readme

import ballarch.*
import java.io.File
import java.io.Serializable
import java.nio.file.Files
import kotlin.test.*

data class Pay(val from: Int, val to: Int, val amount: Long) : Serializable

object Bank : Module("bank") {
    private val balance = cell<Int, Long>("balance", 0, Merge.LongSum)

    val pay = step<Pay, Long>("pay") {
        val from = update(balance) { it.from }      // sees it and changes it
        val to = merge(balance) { it.to }           // adds to it without seeing it
        decide { p ->
            if (p.amount <= 0) refuse("amount")
            if (from.value < p.amount) refuse("funds")
            from.value -= p.amount
            to += p.amount
            p.amount
        }
    }
    val pour = step<Int, Unit>("pour") { merge(balance, { it }) { 600 } }
}

object Points : Module("points") {                  // a new module; Bank is not edited
    private val points = cell<Int, Long>("points", 0, Merge.LongSum)
    init { react(Bank.pay) { merge(points, { it.input.from }) { it.reply / 100 } } }
    val of = query("of", points)
}

/** The program in the README of the repository compiles, does what the README says, and is the program below. */
class ReadmeTest {
    @Test fun `it runs`() {
        val dir = Files.createTempDirectory("ballarch")
        for (start in 1..2) Ball(Bank, Points, store = FileStore(dir.resolve("bank.log"))).use { ball ->
            if (start == 1) ball.run(Bank.pour, 1)
            assertEquals(Accepted(500L), ball.run(Bank.pay, Pay(from = 1, to = 2, amount = 500), once = Once(key = "r1", by = "ann")))
            assertEquals(Refused("funds"), ball.run(Bank.pay, Pay(from = 1, to = 2, amount = 500)))
            assertEquals(Refused("amount"), ball.run(Bank.pay, Pay(from = 1, to = 2, amount = -500)))
            assertEquals(Accepted(5L), ball.run(Points.of, 1))
        }
        dir.toFile().deleteRecursively()
    }

    @Test fun `the README and the guide show code that is here`() {
        fun words(f: String) = File("../../../$f").readText()
        fun blocks(f: String) = words(f).split("```kotlin\n").drop(1).flatMap { it.substringBefore("```").lines() }.map { it.trim() }.filter { it.isNotEmpty() && '…' !in it }
        val here = words("reference/kotlin/examples/src/test/kotlin/readme/ReadmeTest.kt").lines().map { it.trim() }.toSet()
        val shop = words("reference/kotlin/examples/src/main/kotlin/shop/Shop.kt").lines().map { it.trim() }.toSet()
        fun missing(lines: List<String>, code: Set<String>) = lines.filter { l -> l !in code && !l.startsWith("val ball = Ball(") && !l.startsWith("ball.run(") && !l.startsWith("val shop = Ball(") && !l.startsWith("val reply =") }
        assertEquals(emptyList(), missing(blocks("README.md"), here))
        assertEquals(emptyList(), missing(blocks("docs/guide.md").filter { "World" !in it }, shop))
    }
}
