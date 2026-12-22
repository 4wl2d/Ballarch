# Ballarch in C

[The specification](../../spec/ballarch.md) in C11, with three machines: in place, in waves on threads, and firmware with
flash and calls. It needs gcc or clang, POSIX threads, and Python 3 for the judge.

```sh
make -j4        # build and check everything; about a minute
make sanitize   # the same programs under the address, undefined-behavior and thread sanitizers
make cost       # instructions of the declared steps and of the same code by hand
make bench      # timings
make deep       # larger budgets for the firmware; about 15 minutes
```

A footprint is one macro. The decision gets one handle per line, and a handle has only what its access allows:
```c
#define give_footprint(_) \
    _(merge, to, balance, in.b) \
    _(merge, top, most, in.b)
BA_STEP(give, request) { merge(add, at.to, in.n); merge(max, at.top, in.n); return accept(0); }
```

| File | Contents |
|---|---|
| `include/` | Kinds, footprints, steps, handles, the matrix of section 4.1; the table of declarations, printed as a manifest |
| `bank.h`, `ledger.c` | The [conformance](../../conformance) program: decisions, then two machines and the trace |
| `waves.h` | Turns the footprints of a batch into waves; a wave decides on all threads, then its changes apply in order |
| `firmware/feeder.h` | A pump whose dose may not be repeated and a valve whose position may: cells and decisions |
| `firmware/machine.c` | Priority ceilings, commits to flash, and calls by section 7 |
| `firmware/explore.c` | A simulated board and every run within a budget of trouble |
| `cost.c`, `bench.c` | What the machine costs |
| `test/` | Aliased keys, programs that must not compile, purity, and the seeded mistakes in `mutants.txt` |

## What is checked

- **B2 at compile time.** `make compile-fail`: 14 wrong programs do not compile, among them an undeclared cell, a look at a
  `set` or `merge` cell, a wrong operator, and a cell of another module (B7).
- **B4.** `make conformance`: the declarations equal `ledger.json`, both machines give `ledger.out` and `ledger.end`, and the
  judge accepts their traces. The 4096 steps take 1491 waves; the longest chain of waits has 1395 steps, and the rest is the
  price of one copy per cell (law 2). With every access taken for `update` they take 2302 waves, with the same answers (law 3).
- **B5, B6, B9, law 6.** `explore` runs one scenario of two turns and two doses. It cuts the power at each word of flash,
  inside a word, before and after a call leaves, and while the controller idles; it loses, delays, doubles and refuses answers; it
  interrupts at each access. The pump counts its doses. `make firmware` does all runs of five budgets, 4.9 million, and
  gives the traces of seven to the judge. `time` in a trace is the clock of the simulated world, not that of the chip. It goes on
  without power, so the judge checks what really happened. It never goes back, so the judge's rules for a stopped clock stay unused.
- **The checks.** `make mutants`: 47 seeded mistakes are each caught, for the expected reason. 14 of them weaken one entry of
  4.1 each. The conformance program catches 12 of those; `read` then `update` and `set` then `set` need `test/alias.c`. The
  three mistakes with `linger` must be seen by the judge, in the run that `explore` finds.

## What it costs

A declared step takes 0.98 to 1.11 times as long as the same code by hand. `make bench` on an Apple M5 Max at load 14 to 23,
medians of several runs: 1.08 to 1.11 times with clang, 0.98 to 1.06 times with gcc 16 (`make clean bench CC=gcc-16`), at about
1.3 ns a step. In waves a step takes 24 to 36 ns on one thread and 90 to 620 ns on 4 threads, so waves are for decisions of
microseconds. With 2 µs of work on one hot cell and 4 threads, `merge` is 2.9 to 3.7 times as fast as `update`.

`make cost` counts instructions with declared steps and by hand: 74 against 76 with clang `-O2`, 73 against 63 with gcc 16
(`make cost CC=gcc-16`), 73 against 64 for a Cortex-M3 with `-Os`. The table of declarations is constant and is left out of a
program that does not use it.

## Limits

- Keys come from the input only. `waves.h` handles 32-bit cells and footprints of at most four lines (`BA_LINES`), without calls; the
  firmware has one cell per kind.
- Each program here is one module: there is no `include`, `guard` or `reaction`.
- The firmware machine is for one core, because masking interrupts does not hold back a second one.
- The firmware has no keys, timers, `lookup` or `read` ports. Without keys, a request whose reply was lost must not be sent again.
- A call without an answer stays open until its deadline, and a late "it happened" ends it as `Done`. Other late answers are
  ignored. "Not this time" is not stored: if the power fails before the next attempt, the dose ends as `Unknown`.
- Without power the clock may run on, stop or go back to 0. In the last two cases an open call can get more time than its port
  says, at most its full time after each start. `explore` tries the first and the last.
- Without `linger`, a late `set` overtakes a newer one: see `late-attempt-overtakes`, `late-answer-ends-the-wait` and
  `restart-does-not-wait` in `mutants.txt`.
- A finished page of flash is assumed to stay readable; if both are damaged, the firmware stops.
- `explore` interrupts between accesses only. Nothing here ran on a real board.
