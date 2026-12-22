# Ballarch in Kotlin

[The specification](../../spec/ballarch.md) for services, tools and apps on the JVM. The library is
[`src/main/kotlin/ballarch`](src/main/kotlin/ballarch): seven files, no dependency besides the standard libraries. No artifact is
published yet, and the code has no software license, so ask the author before you use it in a program. To try it, put
`includeBuild("…/reference/kotlin")` into `settings.gradle.kts` and `implementation("dev.ballarch:ballarch")` into the dependencies.

```sh
./gradlew build     # tests, the judge on their traces, the comparison; needs JDK 21 and Python 3
./gradlew judge     # the same without the comparison
```

| File | Contents |
|---|---|
| `Cell.kt` | Accesses and their relations, merge operators, cells, modules |
| `Step.kt` | Footprints, and what a decision can do with each line of one |
| `Port.kt` | Ports and outcomes |
| `Ball.kt` | The machine: batches, commits, reads, keys, calls, timers, watches |
| `Manifest.kt` | The declarations as data, the rules checked at the start, the lines of the trace |
| `Store.kt` | A log file with checksums and compaction; the interface for other stores |
| `World.kt` | A deterministic world for tests, with a crash before and after every write |

[`examples/`](examples) holds the shop of the [guide](../../docs/guide.md) and the [conformance program](../../conformance).
[`compare/`](compare) holds the comparison with Clean Architecture, with timings.

## The API in short

| Need | Write |
|---|---|
| Read one cell from outside | `val get = query("get", orders)` |
| Read a group | `cell<OrderId, Order?>("orders", null, group = { it.customer })`, where the group is computed from the key; then `val some = readAll(orders) { it }` and `some.entries`. Without the block it is the whole kind |
| A key | It is computed before the decision, also for a line that the decision does not use, so it must not fail. For a line that is sometimes absent, use `includeEach` over a small step |
| A timer | `val end = later { expire }`, then in the decision `end(input, 600_000)`. The braces let `expire` be declared further down; the same holds for `calls(ask) { answered }`. It cannot be taken back, so `expire` checks whether it still applies |
| A port | Its block returns `Done(value)`, `NotDone(reason)` or `NotDone(reason, retry = true)`. An exception means no answer. In the decision, `c.call(request, about, key = …, to = …)`. `to` names what the request changes, such as one gate; calls with the same `to` leave one at a time. Without it, all calls of a `Set` port share one target, and any other call has its own |
| The result of `run` | `Accepted(value)` or `Refused(reason)` |
| A file | `store = FileStore(path)`. Import `java.nio.file.Path` by name, because its package has a `FileStore` too |
| A test | `val w = World(); val b = w.ball(Stock, Orders)`. `w.settle()` runs calls and timers, `w.after(millis) { … }` does something before a later timer, and `w.faults` lists what failed in them |

The KDoc in the sources has the rest.

## How the machine keeps the rules

- **B2.** Each line of a footprint gives a handle that has only what its access allows, so most mistakes do not compile. A `set` or
  `merge` that is declared with its value cannot use a handle at all. So the manifest can say that every accepted run makes this change,
  and that no cell decides where or what.
- **B4, B9.** Callers put their steps in a queue. Whoever gets the lock runs everything that is queued, one step after another, writes one
  record for all of it, publishes the values and wakes the others. A Ball decides on one core at a time; to use more, divide it
  where [law 7](../../spec/ballarch.md#8-laws) allows.
- **Reads.** A step that only reads runs on the caller's thread on the last commit, without a lock. If a commit overtakes it, it starts again.
- **B5.** The answer to a `Once` is a cell, written with the changes of its step and kept for 24 hours unless you say otherwise.
- **B6.** An open call is a cell until its follow-up has committed. A call that may not be repeated is marked in the log before it leaves,
  so it takes three writes; any other takes two. An attempt without an answer is repeated only if the port allows it, or if the repeat
  arrives before the target forgets the key. If the clock is set back while the program is down, to a time before an open call was made,
  the keys of the open calls no longer count. A smaller step back is not noticed, and `keyForMillis` then lasts that much longer.
- **B7, B8, B10.** `Ball(…)` throws if a rule is broken, or if an open call needs a step or a port that is gone. `Manifest(…)` checks the
  same without a store, except for the open calls.

## What is checked

- The conformance program gives the expected answers and cells, and the judge accepts its trace.
- Every rule that `Manifest` checks is broken once. `World` runs every decision twice to find impure ones (B3).
- Calls to ports of each kind, with answers that are lost, refused or late, and a crash before and after every write. The target counts its
  effects.
- The log is cut at many places in its last record, damaged before its end, and compacted while other modules are away. Another process
  tries to open it, and callers are interrupted while they write it.
- Threads move money while others read, watch, and close the Ball.
- The judge gets every trace that the tests write, also of expired keys and faulty steps: from the tests in a `World`, and from four with
  threads. The other tests write none.

Not tested: a real loss of power, network file systems, Windows, and long runs.

## Limits

- All cells are in memory and are loaded at the start. While the log is compacted, steps wait. If there is no room for a second file, the
  log is not compacted and keeps growing; nothing reports this.
- The answers to `Once` stay in memory for as long as they are kept, a small one in about 270 bytes. A thousand per second for 24 hours
  need 23 GB, so choose `keepAnswersMillis`.
- At most `maxOpenCalls` calls and timers are open, 100,000 unless you say otherwise. Then every step that declares a call or a timer is
  refused with `Busy.TooManyOpenCalls`, except those that receive an outcome or a timer. A timer stays open until it has run, so count
  timers per second times their length.
- The number of waiting callers is not limited. Limit it where requests come in.
- A timer, a reaction or a step that receives an outcome cannot include a step that has a guard. Let it make a call on a port that runs
  the step on the same Ball with `Once(call.key)`, and map `Refused` to `NotDone`.
- Keys, values, and inputs that come with a `Once` are immutable and have `equals`. In a file they are `Serializable`, or you pass a
  `Codec`. The Ball puts inputs and replies of a step with a `Once`, requests, outcomes, what a call is about and timer inputs into its own
  `Serializable` records. A codec gets these records too; if it hands them to `Codec.Default`, everything inside has to be
  `Serializable`. A value that cannot be written stops the Ball.
- The default codec cannot read a class whose fields have changed, and the Ball does not start. Keep the old class and its kind, give the
  new class a new kind, and move each key before the first request, as `a changed class moves to a new kind` in
  [`StoreTest.kt`](src/test/kotlin/ballarch/StoreTest.kt) does. Open calls and due timers start with the Ball, so a step that receives
  one looks into both kinds until then. Do not fix `serialVersionUID` instead: a new field is then null or 0, also where its type does
  not allow it.
- In a named Java module, declare a stored `object` as a `data object` or open its package to the library; otherwise it may not be equal to itself after a restart.
- `Merge.Sum` and `Merge.LongSum` wrap on overflow.
- One process at a time: a file with the ending `.lock` keeps others out, as far as the file system supports locks.
- This is a reference. It has not run in production.
