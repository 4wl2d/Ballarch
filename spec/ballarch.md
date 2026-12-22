# Ballarch

**Version 3.0.0-draft.** Ballarch is a programming paradigm, *footprint programming*, and this file is its specification. It replaces Core
2.0 and is not compatible with it.

> A program is **steps** over **cells**. A step declares every cell it touches and how.
> The **machine** derives the rest: order, locks, batches, parallelism, transactions, retries and the module graph.

```
step pay(from, to, n)
  update balance[from] as a          -- sees it and changes it
  merge  balance[to]   with +        -- adds to it without seeing it
  decide
    if n < 1: refuse "amount"        -- nobody looks at balance[to], so check what is added
    if a < n: refuse "funds"
    a := a - n;  reply a;  balance[to] += n
```

There is no lock, transaction, repository, retry or thread in this program, and none is missing. From the two declared lines a machine knows
that payments *from* one account wait for each other, that payments *to* one account do not, that a payment must not be repeated without a
key, and which modules it can affect.

Structured programming took away `goto`. Footprint programming takes away *undeclared access*, as Jade did for parallel tasks, and uses the
declaration for repeats, modules and deployment as well. [prior-art.md](prior-art.md) says what is taken from where and what is new.

MUST, SHOULD and MAY are used as in RFC 2119. Section 1 maps goals to mechanisms, 2 defines the terms, 3 lists the rules, 4 to 7 define them
exactly, 8 states what follows from them, 9 maps them to levels, 10 says how to check a program, and 11 says where not to use Ballarch.

## 1. Goals and mechanisms

[evidence.md](../docs/evidence.md) has the measurements for each row, including the ones that Ballarch loses.

| Goal | Mechanism | Why it works |
|---|---|---|
| Usable at any level | The [level contract](#9-levels): four facilities that a level must offer | The rules use only cells, changes, order and commit, and every level from registers to databases has them. One definition with one set of answers runs in Metal, C, SQL and Kotlin, and as RTL in a simulator |
| Rules out mistakes that Clean Architecture does not | B2, B4 and B7: access and ownership are declared and checked, and the order is derived from them | The Dependency Rule limits which names code may mention. It says nothing about when code runs or next to what, and that is where overselling, lost updates and deadlocks come from. A careful Clean program avoids them too, but its rule cannot tell whether it did. [Section 11](#11-limits) lists the mistakes that Ballarch does not find either |
| Less code | The machine owns locking, transactions, outbox, retries, deduplication and change notification | Each of these follows from the footprint, the ports and the key of the request, so writing it by hand adds lines and no information |
| Less coupling | B7 and B8: private cells, and three ways to connect modules | Conflicts between modules are derived, so no module has to know who else touches what |
| Scales with modules | B8: guards and reactions attach from outside | Adding a module edits no other module, except where [section 6](#6-modules) says so. The size is the sum of the modules |
| Fast by default | B4: only a *wait* limits speed. B9: a batch is one commit | Everything that is not a wait may overlap, and one lock or disk write covers a whole batch. How much of this a machine uses is its own choice: the Kotlin reference decides on one thread, and is slower in memory than row locks |

## 2. Terms

| Term | Meaning |
|---|---|
| **Cell** | A named place that holds a value and outlives a step: a register, a buffer element, a variable, a flash record, a row. Cells of one *kind* differ by key. All of them exist from the start with the default value of the kind, so a new record is a change of a cell. |
| **Step** | A decision with a declared footprint. It takes an input, sees some cells, and either changes cells, makes calls and replies, or *refuses* and does nothing. |
| **Access** | What a step does to a cell: `read`, `set`, `merge` or `update`. |
| **Footprint** | The entries that a step declares. An entry has an access and names one cell, a *group* of a kind (all orders of one customer), or a whole kind. |
| **Module** | A set of cell kinds and the steps over them. |
| **Ball** | Everything that one commit can change: a clock domain, the buffers of a GPU, the memory of a chip, a database, the store of a process. |
| **Call** | A request to something that the Ball does not own. Its *outcome* arrives later, as the input of another step. |
| **Attempt** | One sending of a call. |
| **Commit** | The moment when the changes, calls and replies of one or more steps become final together. *Commit order* is the order of all steps, also of those in one commit. |
| **Machine** | Whatever runs steps: a circuit, a kernel scheduler, a set of interrupt priorities, a database, a library. |

## 3. Rules

| | Rule | Why | Checked by |
|---|---|---|---|
| **B1** State | Everything that outlives a step MUST be in a cell. Two names for one storage, or for overlapping storage, MUST count as one cell. | The machine cannot order what it does not see. | The compiler, if cells have typed names; review for aliases |
| **B2** Footprint | A step MUST declare each cell it touches and how, and MUST touch nothing else. It MAY declare more, a whole kind for one cell or `update` for anything, unless [section 6](#6-modules) limits it. | A missing entry is a race. An extra one costs speed and permission to repeat, never correctness (law 3). | The compiler, if cells have typed names; the judge |
| **B3** Decision | A decision MUST depend only on its input and the values it sees. Time, randomness and new ids are inputs. It MUST NOT wait or cause effects. A condition MUST be checked in the step that relies on it: what an earlier step replied is only a hint. | The machine may then run a decision anywhere, twice, or on a guess that it throws away. | Running it twice; review |
| **B4** Order | The result MUST be the same as running the steps one at a time in commit order. | This is what a reader of the code assumes. | The judge; the shuffle test |
| **B5** Repeat | A step or an attempt MUST take effect again only if the [repeat table](#42-may-it-run-again) allows it. With a [key for the run](#42-may-it-run-again) it MUST take effect at most once while the answer is kept. | Crashes and timeouts repeat things. A repeat is harmless, or it is a second charge, and the access says which. | The judge; crash tests |
| **B6** Calls | Everything outside the Ball MUST be reached by a call. A call MUST leave only after the step that made it has committed, and MUST end in exactly one outcome: `Done`, `NotDone` or `Unknown`. Silence MUST NOT be reported as `NotDone`, except for a `read`, which has no effect to be unsure about. | An effect cannot be rolled back, so it must not start before the decision is final. Taking a timeout for a failure is how a customer pays twice. | Crash tests against a target that keeps count |
| **B7** Modules | A cell kind MUST belong to one module, and only steps of that module may touch it. The graph of which module names which MUST have no cycle. | A module can then be read, tested and changed alone. | The declarations, when the program starts |
| **B8** Extension | A module MUST connect to a step of another module only by `include`, `guard` or `reaction` ([section 6](#6-modules)). | For these forms it is known what adding a module changes (law 4). | The declarations, when the program starts |
| **B9** Ball | Changes, calls and reply of a step MUST take effect together or not at all, and nothing may leave the Ball before that. A step MUST NOT touch two Balls. | Between two commits there is a moment when only one has happened. Across Balls that moment has to be visible in the design, as a call. | Crash tests |
| **B10** Change | While a stored value, an open call or a kept key uses it, the name of a cell kind, step or port MUST keep its type and meaning. The default and the merge operator are part of the meaning. | Data and open calls outlive the code. | Comparing two manifests |

A program that breaks a rule is not a Ballarch program, even if its tests pass. A machine that breaks B4, B5, B6 or B9 for a correct program
is not a Ballarch machine.

## 4. Access

| Access | Sees the value | Changes it | Use it for |
|---|---|---|---|
| `read` | yes | no | A condition, a price, a query |
| `set` | no | yes, to a given value | The last value wins: a display, a setting, a new record |
| `merge` | no | yes, by the operator of the kind | A counter, a total, a maximum, a set of tags |
| `update` | yes | yes | The new value depends on the old one: a balance that may not go below zero |

Reading that changes something, such as popping a queue or a clear-on-read register, is an `update`. If two entries of a step name one cell,
they share one working value, and the pair counts as `update` unless both are equal.

**Merge operators.** A kind has at most one. For all values `v` and operands `a`, `b` it MUST satisfy `(v ∘ a) ∘ b = (v ∘ b) ∘ a` exactly.
`max`, `min`, bitwise `or`, set union and integer `+` qualify. The type MUST have room for every sum, or an overflow MUST wrap; a step that
has to fail on overflow must see the value, so it declares `update`. Floating-point `+` does not, because rounding depends on the order. A
sum with a limit qualifies only if all operands have the same sign. A machine that combines operands before it knows `v`, in an adder tree
or in one share per core, also needs an associative operator with a start value.

### 4.1 Two steps on one cell

Let an earlier and a later step in commit order touch the same cell. The pair is

- **wait** if the earlier one changes the cell and the later one sees it: the later step must see that change, so it cannot decide before
  the earlier one has;
- **free** if both `read` or both `merge`: any order gives the same result;
- **order** otherwise: their accesses take effect in commit order, so no step sees a later change, but neither waits for the other's
  decision.

| earlier ↓ later → | `read` | `set` | `merge` | `update` |
|---|---|---|---|---|
| `read` | free | order | order | order |
| `set` | wait | order | order | wait |
| `merge` | wait | order | free | wait |
| `update` | wait | order | order | wait |

A machine MUST respect waits and orders. It SHOULD let everything else overlap, and MAY drop a change that a later `set` in the same commit
replaces before any step has seen it. Commit order is the machine's choice unless the level fixes it, as a FIFO or a lane number does.

### 4.2 May it run again?

The table is for a change whose operand comes from the input alone. *Now* means directly after the first run; *late* means that other steps
may have run in between.

| Access | Again now | Again late |
|---|---|---|
| `read` | yes | yes |
| `set` | yes | only if nothing else changed the cell since |
| `merge`, if `(v ∘ a) ∘ a = v ∘ a` (`max`, `min`, `or`, union) | yes | only if nothing but merges changed the cell since |
| other `merge` (`+`) | no | no |
| `update` | no | no |

A step counts here with everything that runs in it: guards, included steps, reactions, and reactions to included steps. It is as repeatable
as its least repeatable change. If what it changes, or whether it changes anything, depends on cells that one of these parts sees, it may
run again only *now*. A step that makes a call or sets a timer may run again only with a key.

**Keys** make any step repeatable. A machine that is given a key with a step MUST keep the full answer, refusals included, as part of the
same commit. For the same step, caller and key it MUST return that answer without running the step. It MUST refuse the key if what the
caller gave differs; time, random values and ids that the machine adds do not count. It MUST state how long it keeps answers.

## 5. Machine

A machine takes steps from any number of callers and MUST do the following.

1. **Resolve** the footprint. A key comes from the input, or from a cell declared earlier in the same footprint. Until a key is known, the
   entry stands for the whole kind; a key is not known while an earlier step or the step itself may still change the value that it comes
   from. If the step itself changes that value, the key MUST be resolved again, so a step reads what the old key names before it changes the
   value.
2. **Decide** each step on values that respect all waits. Included steps run where the decision runs them, on the same working values.
3. **Commit** in an order that respects all waits and orders. A refused step changes nothing, but the refusal MUST be right at its place in
   that order.
4. **Release** replies, calls and new values when the commit is final, and never earlier. If the machine cannot tell whether a commit became
   durable, it MUST stop and MUST NOT guess.

A query MAY instead run, with its guards and the steps that it includes, on the state after any one commit. No other step may use such a
snapshot, and a guard, an included step or a reaction runs on the values of the step that it belongs to. One machine at a time serves a
Ball: if a second one could open the same store, the store or a fencing number MUST keep it out.

**Speed.** A machine SHOULD commit whatever has queued as one batch and MUST NOT wait to fill a batch: under low load the batch is one step,
under high load it grows by itself. If too many steps or calls are open, it MUST refuse a step before the step begins, unless the step
receives an outcome or a timer. A machine whose waiting steps are blocked callers MAY leave the limit on steps to them, and MUST say so.

The access decides how a cell behaves under load. Steps that all `read` it, or all `merge` into it, may overlap. A cell under `update` is a
queue of length one: its throughput is the batch size divided by the time from decision to commit. If the manifest shows a hot `update`, use
`merge` where the condition is not needed, or divide the cell into shares. A level that locks a merged cell until commit, as a database
does, gets the overlap only by putting many steps into one commit.

## 6. Modules

| Form | Written in | May see | May change | May refuse | Runs |
|---|---|---|---|---|---|
| **include** | the host step | what the included step declares | what the included step declares | yes, and then the whole step refuses | where the host runs it, zero or more times |
| **guard** | another module | the input; its own cells; reading steps it includes | nothing | yes | before every run of the host |
| **reaction** | another module | the input and the reply of the host; its own cells; reading steps, and steps of its own module, that it includes | cells of its own module; it may also make calls | no | after every accepted run of the host, in the same commit |

- A guard runs directly before its host and a reaction directly after it, on the same working values, also when the host is included in
  another step.
- A reaction, and a step that receives an outcome or a timer, MUST NOT have a guard and MUST NOT include, directly or through other steps, a
  step that has one. What they report has already happened, so it cannot be refused. So nobody can add a guard to a step that one of these
  includes; a module that offers such a step should offer a second one for requests, which can be guarded.
- If several guards refuse, the machine MAY report any one of them.
- If a reaction fails, its changes and calls are dropped, the fault is reported, and the host commits. A module that must be able to stop
  the host is a guard or an included step.
- Two reactions to one step MUST NOT touch a common cell, or call a common target, except as *free*, counting everything that runs in them.
  Their order then does not matter, and nobody has to choose it. A check that sees only ports takes each port for one target, so give calls
  to different things different ports.
- In the column *May change*, what a reaction to an included step changes does not count as a change of the step that includes it.
  Everywhere else it does.
- A step that only reads, and receives no outcome or timer, is a *query*. It has no reactions, because it may run without a commit. A
  machine MAY report when its answer changes.

A feature that changes what a step does to its own cells is an edit of that step, not a module.

With `guard` and `reaction` the new module names the old one, so the source dependency points against the flow of control. Clean
Architecture gets this with an interface where control leaves an inner circle. Here it takes no interface, no registration and no edit of
the old module. Database triggers and observers share this property; what B8 adds is the limits that make law 4 hold.

The cells of a new module start with their defaults: a reaction has not seen what happened before it was added. If that counts, the new
module fills its cells from a query of the old one, in a step that includes this query and uses `set`: nothing then comes in between, and
what a reaction has already added is not counted twice. The keys come from the input of this step. If the old module has no such query,
adding one is an edit.

## 7. Calls

A **port** declares how a target outside the Ball behaves:

| Property | Meaning |
|---|---|
| access | What a request does to the target. [4.2](#42-may-it-run-again) then says whether it may be sent again. |
| `repeats` | For `merge` only: a request that arrives twice does the same as one. Without it, it does not. |
| `keyFor` | For how long after the commit of a call the target gives the same key the same answer, final refusals included. The target MUST look for the key before it applies a request or refuses it for good; otherwise `keyFor` is 0. A refusal from before that look-up, as of a login or by a rate limit, is not final: the adapter reports it as *not this time*. If a program gives the key of an earlier call to a new one, it is the time that is then still left. |
| `linger` | For how long after it was sent a request may still take effect, with all queues on the way and in the target. |
| `lookup` | Optional: says what became of a call. It may say *no* only if the effect can no longer happen. |

An attempt is *within* `keyFor` if it is sent at least `linger` before the end of that time, so that it also arrives in time. With `keyFor`
0 no attempt is.

A call is a cell of the Ball from the commit that makes it to the commit that handles its outcome. It names the target, the request, the
step that receives the outcome, and a deadline. The target is the thing that the request changes, such as one valve or one mailbox, not the
service behind it, and all calls that change it go through one port. A `read` of the same thing has a port of its own and is not ordered
with them; to see what a call left behind, make the `read` call in the step that receives its outcome. A request that shares nothing with
others, such as a payment with its own key, has a target of its own.

| Event | The machine MUST |
|---|---|
| The step commits | Send the call. Calls to one target leave one at a time, in commit order: the next leaves when the outcome before it is kept and `linger` has passed since the last attempt without an answer was sent. Calls that one step makes to one target leave in the order in which it made them |
| Answer: the effect happened | End with `Done` |
| Answer: it did not and will not happen | End with `NotDone` if this covers all attempts: no other went unanswered, or all had one key and were within `keyFor`. Otherwise the attempt counts as unanswered |
| Answer: it did not happen this time | Count the attempt as never sent. If no other attempt went unanswered, the machine MAY send again until the deadline. Otherwise the next row decides |
| Silence: a timeout, a lost connection, a restart | Stop sending, unless [4.2](#42-may-it-run-again) allows a repeat *now*, or the call has a key and the next attempt is within `keyFor`. Then the machine MAY send again until the deadline |
| No attempt is left | End with `NotDone` if no attempt went unanswered or the port is `read`. Otherwise ask `lookup`; if it gives no answer, end with `Unknown` |
| The outcome is known | Run the receiving step and close the call in one commit, once |
| The receiving step fails or refuses | Keep the outcome, report the fault, and run the step again at the next start |

- An answer counts for the attempt that it names. If the machine cannot tell which attempt was answered, as after a restart, the last
  attempt counts as unanswered.
- An answer may come after its attempt has counted as silence. While the call has no outcome, the machine SHOULD accept that the effect
  happened, and MAY ignore any other late answer. Neither this nor an answer of `lookup` counts for a later attempt, so the wait for its
  `linger` goes on.
- A restart cannot tell whether a call was sent. The machine MUST either record durably that it is about to send, or count the call as sent
  without an answer. For `linger`, the last attempt to each target counts as sent at the restart, also if its call has ended, unless the
  machine knows when it was sent; a record written before sending does not tell. After a crash that stopped the clock of the machine, no
  open call counts as within `keyFor`.
- `set` calls, and merging calls that 4.2 allows to run again, may be sent again because the order per target keeps this Ball's newer calls
  behind them. If others change the target too, except by the same merge, declare `update`, with a key if it has to be sent again.
- `Unknown` is a result, not an error. The program MUST handle it: show it, reconcile it later, or hand it to a person. A later message from
  the target is the input of an ordinary step.
- In a volatile Ball an open call ends with the Ball. A caller that survives counts it as `Unknown`.

A **timer** is a call to the clock. It runs its step once, not before its time.

## 8. Laws

None of the laws is new; [prior-art.md](prior-art.md) names the sources. [`proof/`](../proof) has the proofs and models, and for each
premise a run that goes wrong without it. Law 6 is checked by visiting every run of small cases (one call with 3 attempts and 2 crashes, two
calls to one target); it is not proved for all.

1. **Serial.** If a machine respects the waits and orders of 4.1, all merge operators satisfy section 4, and all decisions obey B2 and B3,
   then the final state and every reply are those of running the steps one at a time in commit order.
2. **Only waits cost time.** A machine with room for several values of a cell can finish any set of steps in as many rounds of decisions as
   its longest chain of waits has steps, however many conflicts there are. Until a key that comes from a cell is known, its entry counts
   here as the whole kind. With one copy per cell, orders can add rounds.
3. **Coarser is safe.** Replacing an entry by a wider one, or an access by `update`, keeps law 1. A level that can only lock a whole table,
   or only knows whole kinds before run time, still hosts every program.
4. **Adding a module.** Compare two runs with the same commit order, inputs and outcomes, one of them with a new module that uses B8. A step
   of the new module that includes old steps counts as a call of those steps if it is accepted, and as none if it refuses. If the module has
   no guards, every old cell and every old answer is the same. If it has, the run is the one in which the refused steps were never called.
   Speed and permission to repeat are not covered: the module can add waits, and the manifest shows them.
5. **Repeat.** A repeat that 4.2 allows leaves the same state as one run. A step with a key takes effect at most once, always with the same
   answer, while the key is kept.
6. **One outcome.** In a Ball whose cells survive crashes, with crashes at any point, a call never ends in more than one outcome, and no
   crash leaves it without a way to end. `Done` implies that the effect happened, `NotDone` that it did not. A call that may not be repeated
   is attempted again only after proof that no attempt so far had an effect. Premises: the port tells the truth, an attempt arrives at most
   once, and the clock of the machine is right, though it may stop in a crash.
7. **Cutting a Ball.** Divide the cells into parts. Draw an arrow from part A to part B if a reaction in B follows a step in A. A target
   that two parts call is a part too: draw an arrow to it from each caller, and none for the outcome. The cut is allowed if (a) every step
   with its guards, and every reaction, stays in one part, and so does a step that receives an outcome or a timer with the step that asked
   for it; (b) the arrows form no cycle, whichever way they point, and never go both ways between two parts; (c) a `set` to a target that
   two parts call is declared `update`, because it has another writer. Then everything that one step causes in another part, by its
   reactions and by those of all steps that run in it, can become one message, delivered once and in commit order, and the divided system
   equals a serial run of the undivided one. What is lost is recency: a caller that goes from one part to another may arrive before a
   message does. A cut that fails the premise needs one order for the steps and messages of all parts, or a call and a designed answer to a
   refusal.

## 9. Levels

**Level contract.** A level can host Ballarch if it offers

1. places with names that do not alias (B1),
2. for each access in use, a change of one cell that cannot be seen half done,
3. a way to let one step see what an earlier one changed: a clock edge, a barrier, a lock, a queue,
4. only if the state must survive a crash: a way to make a set of changes durable as a whole.

A level that may run a step more than once by itself, such as a queue with at-least-once delivery, may only run steps that are repeatable
late or carry a key.

| | RTL | GPU | Firmware | Database | Service or app |
|---|---|---|---|---|---|
| Cell | register, memory word | buffer element | variable, flash record | row | value under a key |
| Step | request in a lane | item in a dispatch | handler | transaction | request, click, outcome |
| Ball | clock domain | buffers of one batch | RAM and flash of one chip | database or shard | store of one process |
| Wait | stall or forwarding | next wave, after a barrier | masking up to a ceiling; between cores also a spinlock | row lock, validation | next in the batch |
| Order | priority of the lanes | highest index wins | as for a wait | row lock | position in the batch |
| Commit | clock edge | completion of the last command buffer | checksummed record | `COMMIT` | one record in the log |
| Reference | [`rtl/`](../reference/rtl) | [`metal/`](../reference/metal) | [`c/`](../reference/c) | [`sql/`](../reference/sql) | [`kotlin/`](../reference/kotlin) |

On a chip with RAM and flash, a restart sets the volatile cells to their defaults, as if one step had done it.

| Access | RTL | GPU | CPU | SQL | HTTP | Device register |
|---|---|---|---|---|---|---|
| `read` | read port | load | load | `SELECT … FOR SHARE`, or validation at commit | `GET` | RO |
| `set` | write port | highest index stores | store | `SET v = ?` | `PUT` | RW, written whole |
| `merge` | adder or OR tree | atomic add, max, or | `fetch_add`, or one share per core | `SET v = v + ?`, in a type with room for the sum | `POST` whose order does not matter, such as adding a tag | W1S |
| `update` | read, compute, write | reserve, then store | lock, or compare-and-swap | `SELECT … FOR UPDATE` | `POST` with a key | RMW, W1C, clear on read, FIFO |

- The entries of a column have to work together. A bare `fetch_add` does not wait for a lock. Use it only for a cell that no step sets or
  updates, and only if no step touches two such cells. Otherwise merge under the lock.
- In SQL a cell without a row has the default, but it can be neither locked nor updated. Create the row first
  (`INSERT … ON CONFLICT DO NOTHING`). An upsert alone is enough only if the step does not see the cell, or if the transactions are
  serializable. A group or a whole kind needs a table lock or serializable transactions.

Between two clock domains, two chips, two shards or two services there is no common commit. They are two Balls, connected by calls.
[mappings.md](mappings.md) maps the outcomes to AXI, PCIe, NVMe, CAN, HTTP, gRPC, MCP and user interfaces.

## 10. Checking a program

- **Manifest.** The declarations alone give a file with all modules, kinds, steps, accesses and ports. From it
  [`tools/ballarch.py`](../tools/ballarch.py) derives who names whom, which steps wait for which and on what, the possible cuts of law 7,
  the repeat permission of every step, and the breaks of B10 between two versions.
- **Judge.** A machine can write a trace: what each step saw, did and answered, in commit order. The judge replays it. If every value that
  was seen is the value that the replay has at that point, the run was serial. The judge also checks footprints, and calls against the
  target's own count.
- **Shuffle test.** Run a workload in several orders that swap only free pairs, and compare. This finds a wrong merge operator and an
  undeclared access.
- **Crash test.** Stop before and after every write, restart, and check the cells and the target. A scenario has few writes, so all of them
  can be tested.
- **Conformance.** A machine conforms if it gives the expected answers and final cells for the program in [`conformance/`](../conformance)
  and the judge accepts its trace. In that program every pair of accesses meets on one cell. Machines that start steps early also need the
  shuffle test, and machines that make calls the crash test.

## 11. Limits

- **Little shared state.** For a program that computes one thing from another, Ballarch adds declarations and gives little back.
- **A step must be short.** It holds up every step that waits for it. Long work is a call to a worker, and the result comes back as a step.
- **Unknown footprints.** If the cells to touch emerge only while computing, as in a graph search, the entry is a whole kind and the steps
  run one after another.
- **What no check finds.** A condition that is checked outside the step that relies on it, a missing key on a request, a port that promises
  more than its target does, and an effect hidden inside a decision.
- **Liveness.** That a call is answered, or that a queue drains, is up to the target and the load.
- **Not a security boundary.** A footprint says what correct code does. It does not contain hostile code.
- **Below the contract.** Asynchronous circuits, analog circuits and relaxed memory orders are what machines are built on. Steps are not
  written there.
