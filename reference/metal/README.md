# Metal reference

The [conformance program](../../conformance) on a GPU. It needs macOS and a Swift 6 compiler. Run from the root of the repository:

```sh
xcrun swiftc -O reference/metal/*.swift -o "$TMPDIR/ledger" && "$TMPDIR/ledger" "$TMPDIR/ledger.jsonl"   # about 10 s; exit code 0: all checks passed
python3 tools/ballarch.py judge "$TMPDIR/ledger.jsonl" --manifest conformance/ledger.json
"$TMPDIR/ledger" bench
```

| File | Contents |
|---|---|
| `ledger.swift` | The program: footprint table and decision. The same program as a loop, and the trace |
| `machine.swift` | The relation of [section 4.1](../../spec/ballarch.md#41-two-steps-on-one-cell), what is derived from it, and the host side of a batch |
| `machine.metal` | The passes of a wave |
| `main.swift` | Conformance, random tests against the loop, mutants, benchmark |

## What is checked

- The footprint table is that of `ledger.json`, the answers and final cells are those of `ledger.out` and `ledger.end`, and the judge accepts the trace.
- 120 random ledgers equal the loop, also with every access declared as `update` (law 3), and so do 120 random footprint tables within the [limits](#limits). Every step decides in the wave that the test computes for it.
- 21 seeded mistakes are found. For 12 of them the machine takes a pair of accesses that is not free for free. The ledger alone misses two of these, a `read` before an `update` and a `set` before a `merge`, because no step that sets, or that only reads, waits for another cell. The random tables find them.

Not tested: a GPU other than the one below, and a device that fails.

## How the machine keeps the order

The commit order is the index of a step. Each cell has a slot for each access. A batch runs in waves:

1. Steps whose changes are not in the cells yet write their index to the slots of their cells, by atomic `min`.
2. A step decides if no slot that it waits for holds an earlier index. It logs what it saw, its answer and its changes.
3. The slots are cleared, and the steps that are still undecided write their index again.
4. A decided change goes to its cell if no earlier undecided step holds it back: the store with the highest index, then the merges after it.

A step decides without waiting for its orders; they only delay its changes. The host derives the slots that an entry waits for or is held by from the
footprint table. From the footprints of the passes it derives their arguments, so that an undeclared buffer or access does not compile (B2), and the
barriers: a buffer needs one between two passes if and only if their accesses are not free. A wave has 18 barriers. On this GPU, results
stay right without any one of 16 of them, because another buffer has a barrier at the same place, so the test also checks the list of barriers.

## Law 2, measured

**A plain CPU loop is faster in every row.** The decision is small, and no larger one was measured. The rows show what the number of waves depends on:
*conflicts* is the longest chain if every pair that is not free counts, *waits* the longest chain of waits. Both are computed on the CPU.

`bench` on an Apple M5 Max at load 20, median of 9 interleaved runs. GPU time leaves out filling and reading the buffers; with it the first row takes 5.7 ms.

| Workload | Steps | Conflicts | Waits | Waves | GPU, ms | CPU loop, ms |
|---|---|---|---|---|---|---|
| random payers and payees | 262144 | 14 | 11 | 11 | 1.805 | 0.946 |
| random payers and payees | 4096 | 10 | 8 | 8 | 0.217 | 0.010 |
| one payee, `merge balance[b]` | 4096 | 6 | 6 | 6 | 0.214 | 0.009 |
| one payee, `update balance[b]` | 4096 | 4096 | 4096 | 4096 | 120.450 | 0.011 |
| one limit, set by every step | 4096 | 4096 | 1 | 1 | 0.075 | 0.007 |

## Limits

- A GPU has no all-or-nothing commit. A command buffer that fails, for example because the device is lost, may leave some of the changes in the buffers. The machine returns cells only after the last command buffer has completed, and the caller keeps the old cells until then. Durable cells, keys and calls are up to the host.
- Some stages may run an item more than once: Vulkan allows it for vertex, tessellation and geometry shaders. A step there must be repeatable *late* or carry a key. This machine uses compute passes only, and relies on a completed dispatch to have run each item once.
- A cell has one copy, so a step that only reads a cell holds back later changes to it until it has decided. A batch can then need more waves than its longest chain of waits: 1425 against 1395 for `ledger.in`.
- Every wave visits every step, so a chain of `n` waits costs `n²` visits.
- A step has at most four entries, and at most one `set` or `update` per kind, so a transfer that sees both balances does not run here. The machine refuses such a table with a message. Cells are 32-bit, and their keys are the operands `a` and `b`.
- The program is one module: there is no `include`, `guard` or `reaction`. A step has no [key for its run](../../spec/ballarch.md#42-may-it-run-again).
