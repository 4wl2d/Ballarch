# Evidence

What has been measured, proved or tested for each goal of the [specification](../spec/ballarch.md#1-goals-and-mechanisms), and what has not.
Everything ran on one Mac (Apple M5 Max) that was busy with other work. The linked README of each part has the full tables and the commands.

## 1. Usable at any level

One program is defined in [`conformance/`](../conformance): 4,096 steps in which every pair of accesses meets on one cell. It is written
once per level. Four machines give the same answers and final cells, and one judge accepts their traces. The circuit has done so only in an
interpreter that is not in the repository.

| Level | Machine | Beyond the conformance program |
|---|---|---|
| Circuit | [SystemVerilog](../reference/rtl), 1 to 8 steps per clock edge | z3: an edge equals its steps run one after another |
| GPU | [Metal](../reference/metal), waves of compute passes | 120 random programs equal a loop; 21 seeded mistakes found |
| Native code | [C](../reference/c), in place and in waves | 47 seeded mistakes found, with those of the firmware |
| Firmware | [C](../reference/c), with flash and calls; does not run the conformance program | 4.9 million runs with power cuts and lost answers |
| Database | [SQLite](../reference/sql) | Killed at 141 points; 50 seeded mistakes found |
| Service | [Kotlin](../reference/kotlin) | A crash before and after every write; 380 traces judged |

**Not shown.** The program is one module without keys or calls. `include`, `guard` and `reaction` have run only in Kotlin, and keys only in
SQL and Kotlin. Calls run in all but Metal, each with a program of its own. That modules work the same way below the service level is not
shown. No simulator for the circuit was at hand; CI is set up to run Icarus Verilog, Verilator and Yosys, and has not run yet. The firmware
ran on a simulated board. The PostgreSQL statements were not run. No level below registers is covered
([limits](../spec/ballarch.md#11-limits)).

## 2. New, and rules out mistakes that Clean Architecture does not

**New.** [prior-art.md](../spec/prior-art.md) lists about 40 sources and what is taken from each. What remains is one vocabulary of accesses
for cells and outside targets that says what may overlap and also separates a repeat now from a repeat late, the possible cuts of a system
listed from its module declarations, and one definition with one judge from circuit to service. The laws are not new. [`proof/`](../proof)
proves or checks them, and shows for each premise a run that goes wrong without it.

**Mistakes.** The same bank was written [four ways](../reference/kotlin/compare), and seven mistakes were seeded in it. The eighth row was
tried apart from them.

| Seeded mistake | Clean Architecture | Ballarch |
|---|---|---|
| The lock of a balance is missing | Compiles; overdraws in 20 of 20 rounds | Does not compile |
| Locks are taken in the order of the request | Deadlock | Has no locks to order |
| A new feature locks its account last | Deadlock | Has no locks to order |
| A module writes the data of another | Compiles; changes a balance | Does not compile, or does not start |
| The check runs before the transaction | Overdraws | **The same** |
| The request key is not passed on | Pays twice | **The same** |
| The mail is sent inside the decision | A mail without a transfer after a crash | **The same**, and it holds up more transfers |
| A business rule names an HTTP client or JDBC | Breaks the Dependency Rule; a check of the imports finds it | **Compiles and starts.** Using it in a decision breaks B3, and no check finds it |

None of the first seven breaks the Dependency Rule. A Clean program written with care has none of them either. The first three, and the last
remark of the seventh, need a database that overlaps transactions under locks set by hand. With serializable transactions, which the program
has to repeat when the database aborts them, or with one writer at a time as in SQLite, the same Clean program has none of the three.

The last row is what Clean Architecture is made for, and Ballarch does not give it: its steps name the library that runs them. A rule that
has to stay free of it can be a plain function that the decision calls.

**Not shown.** How often people make these mistakes, and whether they make fewer with Ballarch. The list is not a sample.

## 3. Less code and coupling

| The bank, without libraries | Clean | Least code that keeps the Dependency Rule | Ballarch |
|---|---:|---:|---:|
| Lines, first version | 147 | 92 | 93 |
| Lines, with six more features | 303 | 183 | 195 |
| References between packages, first version | 59 | 18 | 4 |
| References between packages, with six more features | 164 | 106 | 75 |
| References to the platform or the library, with six more features | 42 | 26 | 156 |
| Existing files edited for the six features | 12 (10 without an increment lock) | 12 (10) | 7 |

Ballarch has about two thirds of the lines of Clean Architecture as it is commonly taught, and no fewer than the shortest layered version.
Its modules name each other less and their library more. The library is 1,032 lines, which one program has to carry or share. Counted in,
Ballarch is shorter than Clean from about 150 modules on (96 if all are like the daily limit and the points), and never shorter than the
least version.

## 4. Scales with modules

| | Clean | Least | Ballarch |
|---|---:|---:|---:|
| Lines per added module, mean of the five features that are modules | 26.0 | 15.2 | 19.6 |
| Lines changed in other modules | 0 | 0 | 0 |
| Files edited per module | 1 | 1 | 1 |

The table counts the hooks for policies and listeners as already there. The first module that needs them, the daily limit, also changes
three old files in Clean and in the least version (12 lines added, 3 removed), and none in Ballarch.

Growth is linear in all three, so size alone is no reason for Ballarch. The difference is what a new module can break: law 4 says that a
module without guards changes old cells and old answers only by calling old steps, as any caller could, and `Ball(…)` refuses to start a
module that touches old cells in any other way. In the other two versions this holds as long as nobody writes to a foreign table.

**Not shown.** Real programs with dozens of modules, and teams. More than six modules were generated copies. Two edits remain: a guard
cannot be added to a step that a timer, an outcome step or a reaction includes, and a module that needs old data needs a query that shows
it.

## 5. Fast by default

What the footprint gives a machine:

| Where | Effect | Measured |
|---|---|---|
| Kotlin, file, 16 callers paying one account | `merge` does not hold a lock during the disk write | 9 to 12 times the rate of Clean with row locks, in three runs. If the database has increment locks, Ballarch has 0.74 to 0.90 of the rate of the least version |
| SQLite, 256 open steps | One commit for all that wait | About 75 times the rate of one commit per step, the median of five runs that gave 67 to 106 |
| Circuit, 4 lanes, everybody pays one account | Merges share an edge | 3.35 steps per edge; 1.00 with a lock per cell. Computed from the equations, not simulated |
| GPU, 4,096 payments to one account | Merges share a wave | 6 waves instead of 4,096, 0.2 ms instead of 120 ms |
| C, 4 threads, one hot cell, 2 µs of work | The same | 2.9 to 3.7 times as fast as `update` |
| C, one declared step | The declaration leaves little behind | 0.98 to 1.11 times the time of code by hand. Instructions: 74 against 76 with clang, 73 against 63 with gcc, 73 against 64 on a Cortex-M3 |

Where Ballarch is slower:

| Where | Measured |
|---|---|
| Kotlin in memory, 16 callers | 0.23 to 0.31 of the rate of Clean with row locks; 0.59 to 0.77 if nine of ten requests read. The library decides on one thread, and handing over costs more than the decision |
| Kotlin, file, 16 callers, no account whose lock everybody waits for | 0.88 to 1.01 of the rate of Clean; 0.78 to 0.86 with all six features |
| GPU against a loop on the CPU | The loop is faster in every row, because the decisions are tiny |
| C in waves, tiny decisions | 24 to 620 ns per step, against 1.3 ns in place |

With one caller Kotlin and Clean are equally fast, in memory and with a file. So the gain is where steps meet on one cell, and the loss is
where many independent steps are ready at once, most of all without a disk. If a service needs more than a few hundred thousand steps per
second in memory, write a machine that decides in parallel, as the C and GPU references do, or divide the Ball where
[law 7](../spec/ballarch.md#8-laws) allows it. It allows no cut of this bank, because a transfer touches two accounts.

**Not shown.** A divided Ball, and a parallel machine for Kotlin.

## 6. A specification

The normative text is one file of about 5,900 words. In version 2 it had 19,000, and all documents together had 92,600; now they have about
26,900. The rest is this page, a [guide](guide.md), the mappings, the prior art, a Russian summary, a skill, and a README for the
conformance program, the proofs, the comparison and each reference.

Each rule has a column that says who checks it, and [section 11](../spec/ballarch.md#11-limits) lists what no check finds.
