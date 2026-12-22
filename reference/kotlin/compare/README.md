# The same bank, four ways

One small program, written as Clean Architecture, as the least code that keeps the Dependency Rule, and with Ballarch.

What the comparison shows:

- **Size.** Ballarch needs about two thirds of the code of `clean` and slightly more lines than `lean`, not counting the library. Counting
  it, Ballarch is smaller than `clean` only from about 150 modules on (95 if all are like F1 and F2), and never smaller than `lean`.
- **Coupling.** The first module that extends the transfer edits four files in `clean` and `lean` and one in Ballarch. Each later module
  edits one file in all three. A change of the transfer itself edits four files, four, and two; two of the four only add an increment
  lock for the fee account, which speed needs and correctness does not. The modules of Ballarch name each other less, and their library
  more.
- **Mistakes.** Seven were seeded. Four of them run in `clean` and `lean`, and Ballarch rules them out. Three of these four depend on the
  database. The other three mistakes run everywhere.
- **Speed.** In memory with 16 callers `clean` and `lean` are 3.2 to 4.4 times as fast, and 1.3 to 1.7 times if most requests read. With
  one caller there is no clear difference, and none with a file and 16 callers in the first version. With all six features Ballarch is
  then 14 to 23 percent slower. If all pay one account, it is about 9 to 12 times as fast as `clean` and `lean` with row locks.

What it does not show: how large programs or teams fare, how long the versions take to write or to learn, how often people make these
mistakes, and how a real database or framework compares. All versions have the same author, and more than six modules are generated
copies.

## The program

It moves money between accounts: amount above 0 and up to a threshold, both accounts exist, no overdraft, a history for both, a balance
query, and a request handler that turns answers into status codes. It must be correct with many callers and after a crash at any write,
and give a repeated request its first answer.

- `clean`: hexagonal architecture as commonly taught, with domain, input and output ports, services, controllers, persistence with a
  mapper, and a composition root.
- `lean`: one generic storage port, no input ports, no mapper, and features that subscribe to the account service.
- `ballarch`: modules with steps over cells.
- `script`: one function with one lock and three maps, as a lower bound. It has no features and scans all entries for a history.

All versions pass the same tests; they differ in which refusal a request gets that fails several checks. All store the balance, find a
history by its account, and write to the store of the Ballarch library.
`clean` and `lean` stand on [`platform/`](platform), which takes the place of a database and a transaction library: row locks, increment
locks, an index, savepoints, group commit with a short delay, an outbox, and answers kept per request key. With an increment lock,
transactions can add to one row at the same time, where most databases lock it. Neither the platform nor the Ballarch library counts as
program. From `reference/kotlin`:

```sh
./gradlew :compare:test                      # the behavior and the mistakes; needs Python 3 for the generated modules
python3 compare/measure.py                   # prints the tables of the next section
python3 compare/measure.py check             # compares them, and the sentences about them, with the code; `write` updates the tables
./gradlew :compare:bench --args="7 memory"   # the last table, about a minute; or "7 file", about two minutes
```

## Code

A line is a line of code without comments, blank lines, imports and package lines.

| first version | domain and services, or module | output ports | persistence | web | composition root | all lines | tokens | lines with F1 to F6 | tokens with F1 to F6 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| clean | 62 | 11 | 27 | 30 | 17 | 147 | 1367 | 303 | 2849 |
| lean | 36 | 12 | 12 | 23 | 9 | 92 | 1085 | 183 | 2154 |
| ballarch | 52 | 0 | 0 | 26 | 15 | 93 | 979 | 195 | 1970 |
| script |  |  |  |  |  | 57 | 921 |  |  |

A reference is a class or member that the compiled code of another package names, counted once per package. The business rules are the
program without its composition root, adapters, persistence and web part.

| references | clean | lean | ballarch |
| --- | ---: | ---: | ---: |
| between packages, first version | 59 | 18 | 4 |
| between packages, with F1 to F6 | 164 | 106 | 75 |
| to the platform or the library, first version | 15 | 14 | 47 |
| the same, with F1 to F6 | 42 | 26 | 156 |
| of these, in the business rules | 0 | 0 | 132 |

Six features follow, one after another. `a + b − c` means lines in new files, lines added to existing files, and lines removed from them.
Files are new + edited. References are the new ones between features. F1 also brings the hooks for policies and listeners to `clean` and
`lean`; a design that has them from the start pays for them earlier.

| step | clean: lines | clean: files | clean: refs | lean: lines | lean: files | lean: refs | ballarch: lines | ballarch: files | ballarch: refs |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| F1 daily limit | 23 + 20 − 4 | 3 + 4 | 18 | 10 + 14 − 4 | 1 + 4 | 22 | 10 + 2 − 0 | 1 + 1 | 11 |
| F2 points | 21 + 3 − 0 | 3 + 1 | 14 | 8 + 2 − 0 | 1 + 1 | 14 | 8 + 3 − 0 | 1 + 1 | 11 |
| F3 freeze | 35 + 3 − 0 | 3 + 1 | 25 | 16 + 2 − 0 | 1 + 1 | 23 | 19 + 3 − 0 | 1 + 1 | 16 |
| F4 mail | 27 + 3 − 0 | 3 + 1 | 17 | 22 + 4 − 1 | 2 + 1 | 16 | 30 + 3 − 0 | 1 + 1 | 18 |
| F5 statement | 18 + 1 − 0 | 2 + 1 | 14 | 11 + 1 − 0 | 1 + 1 | 10 | 17 + 3 − 0 | 1 + 1 | 12 |
| F6 fee | 0 + 11 − 5 | 0 + 4 | 1 | 0 + 10 − 4 | 0 + 4 | 3 | 0 + 5 − 1 | 0 + 2 | 3 |
| all six | 124 + 41 − 9 | 14 + 12 | 89 | 67 + 33 − 9 | 6 + 12 | 88 | 84 + 19 − 1 | 5 + 7 | 71 |

The next table has the lines that a module adds, less those that it removes, with the hooks of F1 already there. F6 is not a module.
Break-even is the number of modules after which program and library together have fewer lines than the other side, with its platform free
or counted.
The library has 1032 code lines, the platform 156.

| net lines | F1 daily limit | F2 points | F3 freeze | F4 mail | F5 statement | mean | break-even, platform free | break-even, platform counted |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| clean | 19 | 24 | 38 | 30 | 19 | 26.0 | 150 modules | 125 modules |
| lean | 11 | 10 | 18 | 25 | 12 | 15.2 | never | never |
| ballarch | 12 | 11 | 22 | 33 | 20 | 19.6 |  |  |

For more modules, `measure.py` copies F1 and F2 in turn. In them Ballarch does better than on average: over F1 to F5 it takes 19.6 lines
per module, `clean` 26.0 and `lean` 15.2. Growth is linear on every side. Each module edits one file, the composition root; with component
scanning, `clean` would edit none.

| generated modules | lines with 1 | with 8 | with 32 | lines per module | tokens per module | files edited per module | lines removed | break-even, platform free | break-even, platform counted |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| clean | 186 | 339 | 855 | 21.5 | 205 | 1 | 0 | 96 modules | 80 modules |
| lean | 112 | 185 | 437 | 10.5 | 117 | 1 | 0 | never | never |
| ballarch | 105 | 185 | 461 | 11.5 | 111 | 1 | 0 |  |  |

## Mistakes

Each row is a version with one mistake, seeded by [`build.gradle.kts`](build.gradle.kts) and tested in
[`MistakesTest`](test/MistakesTest.kt). "Passes" means that it compiles and that the checks with one caller succeed. None breaks
the Dependency Rule, which limits what a file may name.

| Mistake | `clean` and `lean` | `ballarch` |
|---|---|---|
| The line that protects the decision is missing | No lock: passes; with 8 callers it overdrew in 20 of 20 rounds | No access: does not compile. The same for `read` or `merge` in place of `update` |
| Locks are taken in the order of the request | Passes; two callers deadlock | There are no locks to order |
| F6: the fee account is locked after the others | Passes; a payment from the fee account deadlocks | There are no locks to order |
| A module writes the data of another one | Runs, and changes a balance | Does not compile. If the cell is not private, the program does not start (B7) |
| The check runs before the transaction or the step | Passes, unless a request is repeated; overdrew in 20 of 20 rounds | **The same** |
| The request key is not passed on | A repeated request pays twice | **The same** |
| The mail is sent inside the decision | Passes; after a crash there is a mail without a transfer | **The same**, and all other transfers wait for the mail server. In `clean` and `lean` only those of the two accounts wait |

The missing lock, the lock order and the fee account, and the last remark in the table, need a database that overlaps transactions under
locks set by hand. With serializable transactions, which the program has to repeat when the database aborts them, or with one writer at a
time as in SQLite, the same `clean` and `lean` have none of these three mistakes.

A listener or reaction that fails does not stop the transfer in any version.

## Speed

Requests through the request handler, with 1,000 accounts and a key per transfer. Rates are medians of 7 rounds; ratios are taken per
round, with their range. Apple M5 Max with 18 cores, shared with other work; the last column is its load. It was 16 to 24, so a quiet
machine gives higher rates and perhaps other ratios.

| requests per second | clean | lean | ballarch | script | ballarch / clean | ballarch / lean | load |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| memory, 1 caller | 632,634 | 667,208 | 604,057 | 1,397,218 | 0.96 (0.83 to 1.59) | 0.89 (0.82 to 0.94) | 23 to 22 |
| memory, 16 callers | 2,410,831 | 2,374,677 | 548,527 | 918,418 | 0.23 (0.20 to 0.32) | 0.23 (0.19 to 0.38) | 21 to 21 |
| memory, 16 callers, 9 of 10 read a history | 2,920,896 | 2,891,383 | 1,763,077 |  | 0.60 (0.54 to 0.73) | 0.61 (0.53 to 0.64) | 23 to 24 |
| file, 1 caller | 244 | 237 | 242 | 242 | 1.01 (0.92 to 1.09) | 1.00 (0.89 to 1.27) | 24 to 22 |
| file, 16 callers | 2,146 | 2,321 | 2,297 | 230 | 0.94 (0.73 to 1.15) | 0.99 (0.71 to 1.08) | 22 to 21 |
| file, 16 callers, all pay one account | 238 | 238 | 2,779 | 231 | 12.28 (8.74 to 14.51) | 11.68 (9.21 to 15.24) | 21 to 16 |
| the same, `lean` with an increment lock |  | 2,832 | 2,882 |  |  | 0.90 (0.75 to 1.30) | 16 to 17 |
| file, 16 callers, all six features | 2,412 | 2,580 | 2,093 |  | 0.86 (0.77 to 0.95) | 0.81 (0.66 to 1.12) | 17 to 17 |

- Everything was measured three times; the table is the first run. In the second the load rose to 67, and in the third it was 15 to 22. In
  the row in which all pay one account the ratios were then 9.74 and 9.43, and 9.08 and 9.20. All others were within 0.17 of the table.
  The ranges within a run are about as wide, so a difference of a tenth in one run means nothing.
- With a file, callers that commit at the same time share one disk write, except in `script`. With 16 callers, the first version of
  Ballarch was between 12 percent slower and 1 percent faster in the three runs. With all six features it was behind each time, by 14 to
  23 percent.
- Where all pay one account, `clean` and `lean` hold the lock of the receiver during the write, so payments to it queue up; a `merge` does
  not. In the row after it, `lean` with F6 takes an increment lock instead. That is two changed lines. Where the database has such locks,
  Ballarch is then the slower one, by 10 to 26 percent.

## Where Ballarch is worse

- `lean` has fewer lines, in the first version, with all features and per module. Against it the library never pays for itself.
- F4 and F5 take more lines than in `clean` and `lean`, and F1 to F3 more than in `lean`, once `lean` has the hooks of F1.
- Every module names the Ballarch library, also in its business rules. In `clean` and `lean` no rule names the database or a framework,
  so either can be replaced without touching a rule.
- A guard runs before the step that it guards. If a request fails both, the guard answers: from F1 on, a transfer of 6,000 from an account
  that does not exist gets 403 for the daily limit, where `clean` and `lean` give 404. The tests do not cover this.
- Speed in memory with 16 callers. One thread at a time decides, and the others hand over to it and wait; row locks let independent
  transfers run in parallel. A read that a commit overtakes starts again. So more callers make Ballarch slower in memory, and `clean` and
  `lean` faster.
- Speed with a file and 16 callers: with all six features, and where all pay one account if the database has increment locks.
- Three of the mistakes run. The first of them breaks B3, but no tool finds it: each of the two steps is correct by itself.
- F6 changes the rule of the transfer itself, so every version edits the transfer. Guards and reactions do not help.
- The library reads a whole group, not a range of it, so a statement of one month reads all months. `platform/` has the same limit, but a
  real database does not, and it has years of use that this library lacks.
