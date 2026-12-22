# Ballarch as a circuit (SystemVerilog)

- [`rtl/ballarch_ledger.sv`](rtl/ballarch_ledger.sv) runs the [conformance program](../../conformance), up to `LANES` (1 to 8) steps per clock edge.
- [`rtl/ballarch_issuer.sv`](rtl/ballarch_issuer.sv) is [section 7](../../spec/ballarch.md#7-calls) at the edge of a chip: it turns a command into a bus request and reports `DONE`, `NOT_DONE` or `UNKNOWN`, once.

Each circuit is one module in the sense of the specification: there is no `include`, `guard` or `reaction`, and no step or call has a [key for its run](../../spec/ballarch.md#42-may-it-run-again).

`make edges prove` needs z3 and python3 and takes about 5 seconds. `make` runs all checks and also needs Icarus Verilog 12, Verilator 5 and Yosys 0.33 or later.

**What has run.** `edges` and `prove`, with z3 4.15 and 5.4. `sim` and `mutants` have run only in a small two-state interpreter for this subset of SystemVerilog, which is not in the repository. `lint`, `params` and `rules` have not run on these files.

## The ledger

| Specification | Circuit |
|---|---|
| Cell, Ball, commit | register, clock domain, clock edge |
| Commit order | order of arrival; at one edge, lane 0 is first |
| Footprint | one bit per account and access in each lane; the write enables are the same bits, so a lane cannot write outside its footprint |
| `read`, `update` | a read port; `update` writes the subtracted value back |
| `set` | a write port; the last lane wins, and merges in the lanes before it are dropped |
| `merge` | a tree of adders for `+`, a tree of comparators for `max`; the result goes on top of what `set` or `update` left |
| Wait | the lane whose step sees a cell that an earlier lane changes stays for the next edge, with all lanes behind it |
| Reply | a register that changes at the same edge as the cells; steps wait while nobody takes it |

A stall was chosen over forwarding. Forwarding puts the subtractions and comparisons of all lanes in series within one cycle. The stall adds one AND-OR stage per lane, and every decision still reads registers.

Steps per clock edge, from `make edges`. The last column also stalls when two lanes only merge into or set one cell, as a lock per cell would.

| Steps | 1 lane | 2 | 4 | 8 | 4, with locks |
|---|---|---|---|---|---|
| `ledger.in`, all 4096 | 1.00 | 1.56 | 2.06 | 2.32 | 1.54 |
| everybody pays account 5 | 1.00 | 1.90 | 3.35 | 4.23 | 1.00 |
| account 5 pays everybody | 1.00 | 1.00 | 1.00 | 1.00 | 1.00 |
| 10,000 random pays between 16 accounts | 1.00 | 1.88 | 3.01 | 3.44 | 2.40 |

An account that pays is under `update`: its steps form a chain of waits, and more lanes do not help (law 2).

[`formal/lanes.py`](formal/lanes.py) proves with z3, for 1 to 8 lanes at 32 bits and for any cells and steps, that an edge equals its steps run one after another, and that a lane stalls only for a wait. The model repeats the expressions of the RTL by hand. It leaves out the window that feeds the lanes.

## The issuer

READ is a `read`, CONFIG a `set`, FIRE an `update` without a key. The head of the file has the table of outcomes and the contract with the bus: how long an answer may take, how long the device remembers a command id, and the two conditions on the parameters that follow. They are checked at elaboration.

In the terms of section 7:

- `linger` is 0: a request that the device accepted has arrived, so the next call may leave when the outcome is reported.
- `keyFor` is 0. The device applies a repeated CONFIG once because of its command id, but it may refuse before it looks at the id. An error answer to a retry therefore counts as silence. `REFUSED_RETRY_NOT_DONE` in [`checks/issuer_mutants.txt`](checks/issuer_mutants.txt) shows the false `NOT_DONE` that follows otherwise.
- "Not this time" is an offer that the device did not accept. It counts as never sent, and the issuer does not offer it again.

What it leaves out:

- It has one call open at a time and no `lookup`. The deadline is a number of attempts and a time for each.
- It ignores an answer in the cycle of the handshake, which the contract with the bus rules out, and one after the deadline of its attempt. The call can then end with `UNKNOWN` where section 7 has `Done`.
- The outcome is there for one cycle, and upstream has to take it. The cells are volatile, so a call that is open at a reset gets no outcome.

## The checks

| Target | What it shows |
|---|---|
| `lint` | Verilator `-Wall` gives no warning, for the ledger at 1, 2, 3, 4 and 8 lanes. |
| `params` | Parameters outside the ranges are refused; the limits themselves are accepted. |
| `rules` | On the Yosys netlist: state only in flip-flops (B1), one driver per signal (B4), one clock edge, and no path from an input to an output that avoids a flip-flop (B9). Each design in [`lint/`](lint) breaks one of these and must be rejected. |
| `sim` | [`tb_ledger`](tb/tb_ledger.sv): the answers and cells of the conformance program at full speed and with random gaps on both sides, random steps with resets, and after every edge the cells of the serial program. Each of the 16 pairs of accesses on one balance takes exactly the edges that its waits need. The judge accepts the trace with the manifest. [`tb_issuer`](tb/tb_issuer.sv): 8,764 scenarios of lost, late and refused answers at each of three parameter sets, against a device that keeps count. |
| `mutants` | 22 seeded bugs of the issuer and [22 of the ledger](checks/ledger_mutants.py) each fail a named check. The judge rejects the trace of the ledger that never waits. |
| `edges`, `prove` | The table and the proof above, 14 mutants of the proof, and that the benches count the same edges as the equations. |

Not checked: timing and area after synthesis, unknown values (X) beyond what Icarus shows, crossings between clocks, several masters, and buses that reorder requests.
