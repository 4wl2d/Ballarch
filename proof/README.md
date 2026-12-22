# Proofs and models of the laws

```
proof/run.sh
```

It needs `z3` and Python 3, and no packages; it was run with z3 5.4.1 and 5.5.0 and with Python 3.9 and 3.12. It prints one line per check
and exits with 1 if a check is not as stated. `time proof/run.sh` gave 12 seconds.

| Line | Meaning |
|---|---|
| `proved` | z3 finds no counterexample, for any number of cells, any values and any decisions |
| `checked` | A program visited every run in the scope that the line names |
| `premises` | A concrete program that meets the premises and does something, so the claim is not empty |
| `witness` | A concrete program or run that goes wrong when a premise is dropped |

[`steps.smt2`](steps.smt2) defines the words of the specification: access, wait, order, free, view, run. [`any.smt2`](any.smt2) uses them
with arbitrary cells and values for the claims, [`small.smt2`](small.smt2) with two cells of two bits for the witnesses.

## The laws

The laws are in [section 8](../spec/ballarch.md#8-laws); the table names them by number.

| Law | File | Checked by machine | Argued by hand |
|---|---|---|---|
| 4.1, the matrix | [`access.smt2`](access.smt2) | Free pairs can be swapped, orders need no wait, a change that a `set` replaces can be dropped; a witness for each of the 8 orders and 6 waits | Dropping with any number of steps in between |
| 4, merge operators | [`merge.smt2`](merge.smt2) | What `(v ∘ a) ∘ b = (v ∘ b) ∘ a` is enough for; which operators satisfy it, on 8 bits; floating point on 16 bits | |
| 4, two parts of one step | [`combine.smt2`](combine.smt2) | The combined access is right for swapping and for running again at once | |
| 1, serial | [`law1.smt2`](law1.smt2), [`machine.py`](machine.py) | Two free neighbors can be swapped. Every overlapped run of 3 steps on 2 cells is serial. A step that only reads has a place after any commit | Any number of steps |
| 2, only waits cost time | [`law2.smt2`](law2.smt2), [`machine.py`](machine.py) | A step decides the same before a step that it does not wait for. Rounds, in the same scope | Any number of steps |
| 3, coarser is safe | [`law3.smt2`](law3.smt2) | Laws 1 and 2 hold by what the machine was told; keys that come from cells | |
| 4, adding a module | [`law4.smt2`](law4.smt2) | One commit with a guard, a reaction, an included host or a new step; two reactions | Whole runs |
| 5, repeat | [`law5.smt2`](law5.smt2) | All rows of the table, now and late; keys | |
| 6, one outcome | [`law6.py`](law6.py) | One call with 3 attempts and 2 crashes, which is also a call with a target of its own; two `set` calls to one target with 2 and 1 attempts and a crash that can stop the clock | Nothing: no claim beyond the scope |
| 7, cutting a Ball | [`law7.py`](law7.py) | Every graph of up to 4 parts, with reactions to reactions: with the premise all runs of 4 steps are right, without it some run is wrong. The same for 3 parts of which some are targets that answer | Any size, in the file |

Larger scopes: `machine.py 4 2` checks all programs of 4 steps on 2 cells, `law6.py large` two calls with 2 crashes and up to 2 attempts
each, and more kinds of ports. `time` gave 20 and 39 seconds for them.

## The arguments by hand

**Law 1.** Number the steps in commit order and assume that all steps before step *n* decided as in the serial run. Take a cell that step
*n* sees. Because of the waits, every earlier step that changes the cell has done so when *n* decides. Because of the orders, no later one
has. The earlier changes happened in commit order, except that merges may have changed places. Swapping neighbors puts them back, and
`law1.smt2` says that no swap matters. So *n* sees the serial value, and by B2 and B3 it decides as in the serial run. The final state is
what a step after the last one would see.

**Dropping a change.** Without it only one cell differs. Every step up to the `set` keeps it so, and the `set` ends it.

**Law 2.** Apply the lemma to the steps between, the latest first: a step that waits for none of them decides the same before all of them. A
step that waits decides one round after the last step that it waits for, when everything it sees has been decided.

**Law 4.** Delete the refused steps from the run with the module, and put the old steps that it includes in the place of its own accepted
steps. By induction over the commits, the old cells and the old answers are those of the old program on what is left, in the same commit
order and with the same inputs and outcomes.

## Premises that the checks need

Each of these has a witness: a run that goes wrong without it.

| For | Premise |
|---|---|
| 4.1, law 1 | A step sees the changes that it waits for, and never the change of a later step. Decisions obey B2 and B3, merge operators commute |
| 4.1, dropping | The later step does set the cell, and in the same commit. One that declares a `set` and then refuses replaces nothing, and a crash between two commits loses the `set` |
| Merge operators | An overflow wraps: if it is a fault, the order decides which step fails. Merging operands before the old value is known needs an associative operator with a start value |
| Snapshots | A guard sees the state that its host sees, and never an older one |
| Law 2 | Room for several values of a cell |
| Law 3 | The machine is told at least what the step does. A key is read after every earlier change of its cell, and again after a change by the step itself. Until then later steps count the entry as the whole kind |
| Law 4 | The limits of section 6. A guard runs directly before its host and a reaction directly after it, also inside another step. Two reactions to one step are free with everything that runs in them, also with reactions to steps that they include. A step that refuses counts as never called, also a step of the module that includes an old step; if it is accepted, it counts as a call of the old one |
| Law 5 | The conditions of 4.2, for all parts of the step together: guards, included steps, reactions, and reactions to included steps. A late repeat takes what it changes from the input alone. Refusals are kept, too |
| Law 6, the port | An attempt arrives at most once, and has its effect within `linger`. The target looks up the key before it refuses, and remembers it for `keyFor` after the commit of the first call that has this key. A `lookup` that says no is final. Nobody else changes the target of a `set` |
| Law 6, the machine | The cells survive a crash. The clock may stop in a crash, but is right while the machine runs. A key allows another attempt only while `linger` still fits into `keyFor`, and not after a crash that stopped the clock. "Not this time" allows one only if no other attempt is unanswered. After a restart, an attempt that may have been made counts as just sent, also for a call that has ended, and an answer does not count for it. Neither a late `Done` nor an answer of `lookup` ends the wait for `linger` |
| Law 7 | No undirected cycle of parts, and one direction between two of them; an outcome that goes back does not count. A reaction touches only its own part. An outcome goes to the part that called. All that one step causes in one part arrives as one message, and all messages between two parts use one queue. A target that two parts call counts as a part, and a `set` to it is not sent again. A caller that goes from one part to another can see that a message has not arrived |

## Not covered

- That a call ends. What is checked instead: no state is stuck, and no call gets a second outcome.
- Timers, volatile Balls, two ports to one target, more than two calls to one target, and deadlines of messages in law 7.
- The rounds of law 2 if keys come from cells.
- A key that comes again with a different input, which refusal is reported if two guards refuse, and B10.
- In law 6 time is counted in ticks, `linger` and `keyFor` last one or two of them, and all calls are committed at time 0.
- The models are not the reference machines. Those are checked by their own tests and by the judge.
