<h1 align="center">Ballarch</h1>

<p align="center">
  <a href="spec/ballarch.md"><img src="assets/ballarch-hero.svg" alt="Ballarch: declare every access, derive the rest" width="100%" /></a>
</p>

Ballarch is a programming paradigm and its specification. A program is a set of **steps** over **cells**. A step declares every cell it
touches and how: `read`, `set`, `merge` or `update`. From these declarations the machine that runs the steps derives order, locks, batches,
parallelism, transactions, retries and the module graph, so the program contains none of them.

```kotlin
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
}

object Points : Module("points") {                  // a new module; Bank is not edited
    private val points = cell<Int, Long>("points", 0, Merge.LongSum)
    init { react(Bank.pay) { merge(points, { it.input.from }) { it.reply / 100 } } }
}

val ball = Ball(Bank, Points, store = FileStore(Path.of("bank.log")))
ball.run(Bank.pay, Pay(from = 1, to = 2, amount = 500), once = Once(key = requestId, by = user))
```

This program does not overdraw under concurrent requests, does not pay twice when a request comes again with the same key within 24 hours,
loses neither the payment nor the points in a crash, and commits all waiting payments with one disk write. It states two conditions, a key
and a file. Locks, transactions, retries and batches are left to the machine.

**Read next:** the [specification](spec/ballarch.md) (one sitting) · the [guide](docs/guide.md) (a shop in four modules) ·
[what is new and what is not](spec/prior-art.md) · [на русском](docs/ru/README.md)

## Which rule achieves what

| Goal | Rule or mechanism | Shown by |
|---|---|---|
| Any level, from circuits to services | [Level contract](spec/ballarch.md#9-levels): names, single-cell changes, an order, a commit | [One definition, one set of answers](conformance), run in [Metal](reference/metal), [C](reference/c), [SQL](reference/sql) and [Kotlin](reference/kotlin); the [RTL](reference/rtl) waits for a public simulator |
| Rules out mistakes that Clean Architecture does not | B2, B4, B7: access and ownership are declared and checked, order follows from them. The Dependency Rule covers names only | [Seeded mistakes](docs/evidence.md#2-new-and-rules-out-mistakes-that-clean-architecture-does-not), [proofs](proof) |
| Less code and coupling | Everything that follows from the footprint is written once, in the machine | [Counts](docs/evidence.md#3-less-code-and-coupling) |
| Scales with modules | `guard` and `reaction` attach from outside; a new module edits no old one, except where [section 6](spec/ballarch.md#6-modules) says so | [Growth test](docs/evidence.md#4-scales-with-modules) |
| Fast by default | Only a *wait* limits speed; one commit covers a batch | [Measurements](docs/evidence.md#5-fast-by-default) |
| Reads as a specification | One normative file; each rule has its reason and who checks it; guide, proofs and measurements are elsewhere | [Section 6](docs/evidence.md#6-a-specification) |

**New here**, as far as a search found: one declaration that says what may overlap, what may be repeated now or late, and what a target
outside does with a request; and one definition with one judge from circuit to service. Everything else is taken from earlier work, and
[prior-art.md](spec/prior-art.md) names it.

[evidence.md](docs/evidence.md) also has what Ballarch loses: it is not shorter than a minimal layered program, the Kotlin library reaches a
quarter of the rate of row locks in memory with 16 callers, three of seven seeded mistakes get past it, and its rules name the library that
runs them.

## Use it

The [Kotlin library](reference/kotlin) is about 1,000 lines without dependencies. No artifact is published yet, and **the code has no
software license** ([below](#license-and-authorship)), so ask the author before you use it in a program; its README says how to try it. In
[C](reference/c), Ballarch is a set of macros; a declared step takes about as long as the same code by hand. At other levels, take the
footprints and the [conformance program](conformance), and let the [judge](tools/ballarch.py) check your machine.
[`skills/ballarch`](skills/ballarch) teaches the rules to coding assistants.

## Run the checks

```sh
python3 conformance/ledger.py                          # the expected answers are up to date
(cd reference/kotlin && ./gradlew build)               # JDK 21 and Python
make -C reference/c                                    # gcc or clang, and Python
proof/run.sh                                           # z3 and Python
python3 -m unittest discover -s tools -p 'test_*.py'
```

[CONTRIBUTING.md](CONTRIBUTING.md) lists all checks with what they need.

## Where not to use it

For code without shared state, for a prototype with one user, or where a single database transaction per request already says everything,
plain code is shorter. The specification has [the full list of limits](spec/ballarch.md#11-limits), and the comparison has a section on
[where Ballarch is worse](reference/kotlin/compare/README.md).

## License and authorship

Copyright © 2026 **Vladislav Tomilov (4wl2d)**. Text and diagrams are licensed under [CC BY 4.0](LICENSE); see [NOTICE.md](NOTICE.md). **The
code has no software license yet**, so by default you may read it but not reuse it. The project was called Pokeball up to version 1.5; it is
not affiliated with Nintendo.
