# SQL reference

The [conformance program](../../conformance) on SQLite, through Python's standard `sqlite3` module. It needs Python 3.9 and SQLite 3.37 or later.

```sh
python3 reference/sql/bank.py "$TMPDIR/sql.jsonl"          # answers, final cells, and the trace
python3 tools/ballarch.py judge "$TMPDIR/sql.jsonl" --manifest conformance/ledger.json
python3 reference/sql/test.py                              # about a minute
python3 reference/sql/bench.py                             # half a minute
python3 reference/sql/postgres.py                          # statements for PostgreSQL, not run
```

| File | Contents |
|---|---|
| `bank.py` | The program: three kinds of cells, five steps |
| `machine.py` | The footprint as SQL, transactions, keys, the trace |
| `calls.py` | The calls of [section 7](../../spec/ballarch.md#7-calls), from an outbox table |

A kind is a table with a key and a value; a cell without a row has the default. One transaction is one batch: whatever queued while the last one was written.
Keys with their answers, calls and the trace are tables of the same database, so they commit with the step. A step writes only after its decision.
A kept answer never expires, so the trace has no `forget` lines. If you delete a row from `once`, add one yourself.

| Access | SQLite | PostgreSQL, Read Committed |
|---|---|---|
| `read` | `SELECT` in the write transaction | `INSERT … ON CONFLICT DO NOTHING`, then `SELECT … FOR SHARE`, before deciding |
| `set` | `INSERT … ON CONFLICT DO UPDATE SET v = ?` | the same |
| `merge` | `… DO UPDATE SET v = plus(v, ?)` or `max(v, ?)`, without a `SELECT`. `plus` is a function of `machine.py` that wraps | the same, with `v + ?`, which fails instead of wrapping, and `greatest` |
| `update` | `SELECT` in the write transaction, then as `set` | `INSERT … ON CONFLICT DO NOTHING`, then `SELECT … FOR UPDATE`, before deciding; then as `set` |

In PostgreSQL a cell to be seen is inserted with its default first, because a missing row cannot be locked.

## Calls

- A call names its target, and calls to one target leave one at a time. A call with the target `None` waits for no other.
- One commit records that an attempt may begin, before it begins. A call that is found with this record, after a time-out or a restart,
  had an attempt without an answer.
- `linger` counts from the moment when that record is found, which is never too early. The time is in the database, so it survives a restart.
- A repeat with a key leaves only if at least `linger` is left of `key_for`. This is checked before the record commits, so `linger` has to
  cover that commit as well.
- If the clock has gone back at a start, it had stopped. Then no key of an open call counts, `linger` begins again, and a deadline keeps the time that was left.
- `deliver` makes one attempt and returns how many milliseconds to wait before the next one. The caller does the waiting.
- An answer that comes after `send` has returned is lost, unless the next attempt or `lookup` hears it. Section 7 says that a machine
  SHOULD accept a late "it happened"; this one leaves that to the adapter.

## Tests

| Part of `test.py` | What it does |
|---|---|
| `conformance` | The 4096 steps in batches of up to 1, 7 and 256: answers, final cells, and the judge with the manifest |
| `rules` | Refusals, faults, keys, undeclared accesses, sums that wrap, too many open steps or calls, which access is sent again, a clock that went back, receiving steps that fail or refuse, a commit that fails, a start that fails, a second machine |
| `crash` | Kills the process before every statement and after every commit of 12 steps, at 141 points, then sends all steps again with the same keys |
| `kill` | Kills it about 70 times during the 4096 steps, at other places each time |
| `calls` | Two calls, to one target or to one each. The first gets each pair of six fates (done, answer lost, request lost, request late, not this time, refused) at each of seven kinds of port, without a crash and with one at each commit and effect: 5127 runs. At one kind the crash also stops the clock. The judge and the target's own count check each run |
| `mutants` | 50 seeded mistakes; the parts above find each one |

A late request arrives after its time-out, `linger` after it was sent. The clock and the target of these tests are simulated.

Not tested: a power failure, a real target, a clock that is set while a call is open, and PostgreSQL. The tests fork, and forked children of
Apple's `/usr/bin/python3` crash on macOS; use another build there.

## What a row lock does to `merge`

An `UPDATE` in PostgreSQL [locks the row against every other change until its transaction ends](https://www.postgresql.org/docs/current/explicit-locking.html#LOCKING-ROWS). Two merges into one row are therefore serial, although 4.1 calls them free:

- A hot row lets one transaction through at a time, under `merge` as under `update`. A merge only holds the lock for less time: from its write, not from a `SELECT` before the decision.
- In Read Committed the second merge waits and then adds to the new value. In Repeatable Read and Serializable [it fails with SQLSTATE 40001](https://www.postgresql.org/docs/current/transaction-iso.html) and has to run again.
- Merges overlap if the cell has several rows whose sum is its value, or if each merge inserts a row. One transaction for many merges needs one lock.

SQLite has one writer at a time, so its steps never overlap, and speed comes from the batch alone. `bench.py` on an Apple M5 Max at load 25 to 31, with a full disk flush per commit: medians of 5 runs of 5 interleaved rounds each. The rates follow the disk and the load.

| Open steps | One commit per step | Natural batching | Steps per commit | Ratio | Ratio in the 5 runs |
|---|---|---|---|---|---|
| 1 | 392/s | 390/s | 1.0 | 1.0 | 1.0 to 1.1 |
| 16 | 365/s | 3210/s | 15.9 | 9.9 | 8.0 to 11.7 |
| 256 | 432/s | 29927/s | 252.3 | 75.2 | 66.6 to 106.0 |

## Limits

- Values are 64-bit integers, and `+` wraps. The judge computes without a limit and rejects the trace of such a sum. Any other value that does
  not fit makes its step fail; the rest of the batch commits.
- Not here: `include`, `guard`, `reaction`, timers, snapshots for reading steps, whole kinds, and keys that come from cells.
- One machine at a time. It locks the file from its start until `close`, also after an error has stopped it. A second machine waits for about
  5 seconds and then fails: `another machine or another program has … open`. If several start at the same moment, all of them may fail.
- While a machine runs, no other program can read the file, and a program that has the file open keeps a machine from starting. The lock is
  one of the file system, and SQLite warns that [network file systems may not keep it](https://www.sqlite.org/howtocorrupt.html).
- The machine gives a step no time and no ids. A step that runs with a key gets them from its caller, who has to send the same ones again.
  If they differ, the key is refused.
- One thread at a time may deliver for a port, so its attempts never overlap, whatever their targets.
- Deadlines, `key_for` and `linger` use the wall clock of the machine. If it stopped in a crash and is not behind at the start, or somebody
  sets it while the machine runs, the machine does not notice.
