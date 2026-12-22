---
name: ballarch
description: "Use when writing or reviewing code that changes shared state, runs concurrently, or calls something that can fail or take effect twice (payments, orders, bookings, sync, device commands, GPU buffers, register blocks), or code that uses Ballarch (cells, steps, read/set/merge/update, guard, reaction, Done/NotDone/Unknown). Any language."
---

<!-- Ballarch by Vladislav Tomilov (4wl2d). Copyright © 2026. CC BY 4.0: https://creativecommons.org/licenses/by/4.0/ -->
<!-- Source: https://github.com/4wl2d/Ballarch, spec/ballarch.md. Provided as is, without warranties. -->

# Ballarch

A program is steps over cells. A step declares every cell it touches and how; order, locks, transactions and retries follow from that and
are not written by hand. When reviewing, report the rule and the line, and change nothing unless asked.

## When it fits

Use it where two requests can meet on one value, or where an effect must not happen twice. Code that computes one thing from another, and
code that one user runs once, stays plain.

## Write

1. **Cells.** List what outlives a step and which module owns it. One fact is one cell; no copies in caches or singletons.
2. **Access.** For each step and cell, ask: does the decision depend on the old value? Does it change?

   | | does not change | changes |
   |---|---|---|
   | **sees** | `read` | `update` |
   | **does not see** | | `set` (it is now this) or `merge` (this much more) |

   `merge` needs an operator whose operands can swap: integer `+`, `max`, `min`, `or`, union. Not float `+`, and not a sum with a limit. If
   a condition guards the change, it is `update`. Check a condition in the step that relies on it; what an earlier step replied may be out
   of date.
3. **Decision.** A pure function of the input and the values seen. Time, random values and ids are inputs. No client, clock,
   log-and-continue or waiting inside. Refuse before or after changing; a refusal undoes everything. Check what is added to a `merge` cell,
   such as its sign: nobody looks at that cell.
4. **Outside.** Whatever cannot be rolled back is a call, made by the step and sent after its commit. Declare what the target does with a
   request (its access) and how long it remembers a key. Handle all three outcomes in the receiving step:
   - `Done`: it happened.
   - `NotDone`: there is evidence that it did not happen. A timeout is not evidence.
   - `Unknown`: it may have happened. Keep it visible and do not undo. Send again only with the same key and only while the target still
     keeps it; otherwise a person decides.
5. **Modules.** Cells are private. To use another module, `include` its step. To add a condition to it, `guard`. To add a consequence,
   `react`. Never edit the old module for either, and never let two modules use each other.
6. **Requests from users.** Give the step a key from the request, scoped to the caller, so that a repeat gets the first answer.

## Without a Ballarch library

The declarations still work as a design. Write the footprint as a comment above the function and implement it with what the platform has:

| | SQL | Threads | GPU | Registers, HTTP |
|---|---|---|---|---|
| `read` | `SELECT … FOR SHARE`; or a plain `SELECT` in a `SERIALIZABLE` transaction that runs again after SQLSTATE 40001 | read under the lock | load | RO, `GET` |
| `set` | `SET v = ?` | store under the lock | store | write, `PUT` |
| `merge` | `SET v = v + ?`, no `SELECT` before it | add under the lock; a bare atomic add only if no step sets or updates the cell and no step touches two such cells | atomic add | W1S |
| `update` | `SELECT … FOR UPDATE`, rows in key order | one lock order | reserve, barrier, store | `POST` with a key; W1C, clear on read |

In SQL a missing row can be neither locked nor updated: create it with its default first (`INSERT … ON CONFLICT DO NOTHING`). An upsert
alone is enough only if the step does not see the cell or the transaction is `SERIALIZABLE`. SQLite has no row locks: begin with `BEGIN
IMMEDIATE`, then a plain `SELECT` is enough.

Changes, the answer for the key, and the calls to send go into one transaction. A worker sends the calls afterwards. After a restart it
cannot tell whether a call was sent. Unless the request may be repeated (a `read`, a `set` with nothing newer behind it, or a key that the
target still knows), commit a mark before sending. A call that is found with the mark and without an outcome ends as `Unknown` and is not
sent again.

## Review

| Look for | Rule |
|---|---|
| State outside cells; two names for one place | B1 |
| Read, then write, with the read not locked or not declared | B2, B4 |
| Clock, random value, client or sleep in a decision | B3 |
| A retry around something that is not a `read`, a `set` or idempotent `merge` with nothing newer in between, or keyed | B5 |
| A client called before or inside the commit; a timeout handled as a failure | B6 |
| A module that touches another's cells or tables | B7 |
| An old module edited to call a new one | B8 |
| A stored name or type changed while data or open calls use it | B10 |
| One cell under `update` in every request | A queue; use `merge` or divide it |

Test by stopping at every write, before and after it, restarting, and repeating the request.
