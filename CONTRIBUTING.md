# Contributing

The most useful contributions, in this order:

1. **A counterexample**: a program that keeps the rules of the [specification](spec/ballarch.md) and still goes wrong, or a law whose
   premises are not enough.
2. **Prior art** that a claim in [spec/prior-art.md](spec/prior-art.md) overlooks.
3. **Another machine**: a level or a language that runs [the conformance program](conformance) and writes a trace that the judge accepts.
4. **A store** for the Kotlin machine, with its crash test.

A change of a rule needs a reason and a check that fails without it. A number in a document needs the command that prints it, there or in
the linked README.

## Checks

| Check | Command | Needs |
|---|---|---|
| The conformance files are what `ledger.py` defines | `python3 conformance/ledger.py` | Python 3.9 |
| The judge and the manifest checks | `python3 -m unittest discover -s tools -p 'test_*.py'` | Python 3.9 |
| The laws | `proof/run.sh` | z3 |
| Kotlin: library, examples, comparison, traces | `cd reference/kotlin && ./gradlew build` | JDK 21, Python 3 |
| Kotlin: the size tables, and the sentences about them, match the code | `cd reference/kotlin && python3 compare/measure.py check` | the build above |
| C: three machines, seeded mistakes | `make -j4 -C reference/c` | gcc or clang, Python 3 |
| SQL: answers, crashes, calls, seeded mistakes | `python3 reference/sql/test.py` | Python 3.9 with SQLite 3.37 |
| Metal | [two commands](reference/metal) | macOS, Swift 6 |
| RTL: proof and steps per edge | `make -C reference/rtl edges prove` | z3 |
| RTL: everything | `make -C reference/rtl` | Icarus Verilog 12, Verilator 5, Yosys, z3 |

[CI](.github/workflows/ci.yml) runs all of them.

## License

Text contributions are accepted under CC BY 4.0 (see [NOTICE.md](NOTICE.md)). Code contributions cannot be accepted until the copyright
holder has chosen a software license.
