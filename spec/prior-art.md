# Prior art

## 1. What is old

Every part of Ballarch existed before it. Deriving parallelism from what code touches goes back to Bernstein (1966). Undeclared access has
been an error since FX and Jade. The four accesses are those of Legion. Atomic steps that become circuits are Bluespec, and footprints that
become interrupt masking are RTIC. Keys and request queues date from 1984 and
1990. For reactions, law 4 is superposition; law 7 is a theorem from 1996 with a premise from 1983. Section 3 lists what remains.

## 2. What is taken

| Idea | From | What Ballarch takes | What it changes |
|---|---|---|---|
| Independent parts | [Bernstein 1966](https://doi.org/10.1109/PGEC.1966.264565) | Parts may overlap if neither writes what the other reads or writes | Splits "writes" in three |
| Modules | [Parnas 1972](https://doi.org/10.1145/361598.361623); the [Acyclic Dependencies Principle](https://www.oreilly.com/library/view/clean-architecture-a/9780134494272/ch14.xhtml) in Martin's book | Private data; no cycle of modules (B7) | Privacy covers stored data, and the program does not start if either is broken |
| Traces | [Mazurkiewicz 1977](https://doi.org/10.7146/dpb.v6i78.7691) | Swapping independent neighbors keeps the result (law 1) | Nothing |
| Renaming, multiversion storage | [Tomasulo 1967](https://doi.org/10.1147/rd.111.0025), [Bohm 2015](https://doi.org/10.14778/2809974.2809981) | Only a read of an earlier change has to wait (law 2) | Nothing |
| Loose coupling, Seuss | [Misra 1991](https://doi.org/10.1007/3-540-54152-7_55), [2001](https://doi.org/10.1007/978-1-4419-8528-6) | Loose coupling means that operations commute; write serially, run concurrently | Seuss declares compatible procedures; here pairs follow from accesses |
| UNITY, superposition | [Chandy, Misra 1988](https://openlibrary.org/isbn/0201058669) | Atomic steps on any architecture; code that assigns only its own variables preserves the old program (law 4) | Adds ownership and guards |
| Effect systems (FX) | [Lucassen, Gifford 1988](https://doi.org/10.1145/73560.73564) | Access is part of an interface | Typed names and a judge replace the type system |
| Jade | [Rinard, Lam 1998](https://doi.org/10.1145/291889.291893) | Declared access, serial meaning, a run-time error for the rest | Adds refusal, repeats, durability, modules |
| Legion | [Bauer 2012](https://doi.org/10.1109/SC.2012.71), [privileges](https://legion.stanford.edu/tutorial/privileges.html) | `READ_ONLY`, `WRITE_DISCARD`, `REDUCE`, `READ_WRITE`; which pairs do not interfere | One operator per cell kind; it also gives the repeat permission, a separate task flag in Legion |
| Tasks with Effects | [Heumann 2013](https://doi.org/10.1145/2442516.2442540) | Declared effects, atomic tasks, whole applications | Adds `set`, `merge`, repeats |
| Bluespec, Kôika, BCL | [Hoe 2004](https://doi.org/10.1109/TCAD.2004.833614), [Bourgeat 2020](https://doi.org/10.1145/3385412.3385965), [King 2012](https://doi.org/10.1145/2150976.2151011) | One-rule-at-a-time meaning; one source for hardware and software | Declares accesses; adds calls |
| RTIC | [Eriksson 2013](https://doi.org/10.1109/SIES.2013.6601482), [book](https://rtic.rs/2/book/en/by-example/resources.html) | A task lists its resources; locks become priority ceilings | Adds `set` and `merge` |
| ACID 2.0, CALM, Hydro | [Helland 2009](https://arxiv.org/abs/0909.1788), [Hellerstein 2020](https://doi.org/10.1145/3369736), [Laddad 2025](https://www2.eecs.berkeley.edu/Pubs/TechRpts/2025/EECS-2025-85.html) | Reordering and repeating are two questions | Asks them per cell; Hydro asks them per stream |
| Commuting updates | [Escrow 1986](https://doi.org/10.1145/7239.7265), [Doppel 2014](https://www.usenix.org/conference/osdi14/technical-sessions/presentation/narula) | A hot total need not be a queue | Nothing |
| Chopping, chains, lazy copies | [3.2](#32-cuts-read-from-module-declarations) | Law 7 | See there |
| Calvin | [Thomson 2012](https://doi.org/10.1145/2213836.2213838) | Known read and write sets; order fixed before running | The machine may choose the order |
| Access lists | [Solana](https://docs.anza.xyz/validator/runtime), [Soroban](https://developers.stellar.org/docs/learn/fundamentals/contract-development/contract-interactions/transaction-simulation) | Undeclared access fails, even for strangers' code | Adds `set` and `merge` |
| Bevy schedules | [docs](https://docs.rs/bevy_ecs/latest/bevy_ecs/schedule/struct.ScheduleBuildSettings.html) | Conflict report; shuffle test | Conflicting steps follow commit order, which Bevy leaves open |
| Keys, outbox | [Birrell, Nelson 1984](https://doi.org/10.1145/2080.357392), [Bernstein, Hsu, Mann 1990](https://doi.org/10.1145/93597.98721) | Remember answers; queue requests in the transaction | The machine does both, as DBOS and Restate do; here the access also says when no key is needed |

## 3. What is new here

"New" means that a search in December 2026 found no earlier work with it. One counterexample refutes a claim.

### 3.1 One access per cell answers both questions

The access of a cell, and for `merge` whether its operator is idempotent, decide what may overlap and what may run again (4.1 and 4.2).
Cells and ports use the same four words. Whether a `merge` is idempotent is declared once per kind or port (`repeats` in the manifest).

Nearest: an HTTP method decides both for a request: [pipelined](https://www.rfc-editor.org/rfc/rfc9112.html#section-9.3.2) safe requests may
run in parallel, and [idempotent](https://www.rfc-editor.org/rfc/rfc9110.html#section-9.2.2) ones may be resent.
[LVish](https://doi.org/10.1145/2594291.2594312) tracks non-idempotent updates in types, so the scheduler knows when it may duplicate work.
[StarPU](https://files.inria.fr/starpu/doc/html/FaultTolerance.html) orders tasks by the access mode of each piece of data, and its retry
excludes tasks that read and write one. Compilers find [idempotent regions](https://doi.org/10.1145/2254064.2254120) by the absence of a
write to what was read.

Not found before: a merge whose operator takes part in the answer, *now* kept apart from *late*, and the same declaration for a target
outside.

### 3.2 Cuts read from module declarations

Law 7 is not new. Its premise is the *strong acyclicity* of Chundi, Rosenkrantz and Ravi, which is sufficient and necessary for copies that
are updated in order after commit.

| Work | Condition for a serial result | Against law 7 |
|---|---|---|
| [SDD-1 1980](https://doi.org/10.1145/320128.320131) | Classes with declared read and write sets, no cycle in their conflict graph, messages of a class in order | The first static test of this kind; its nodes are classes of transactions, not parts |
| [Hsu, Madnick 1983](https://doi.org/10.1145/588058.588081) | Each transaction writes one segment; at most one undirected path between two segments, apart from arcs implied by transitivity | Same premise or weaker, and the lower segment computes anything. It reads old versions by timestamp; law 7 sends messages and needs no common clock |
| [Chundi 1996](https://doi.org/10.1109/ICDE.1996.492196), [restated](https://www.cs.cornell.edu/courses/cs734/2000FA/cached%20papers/chundi-vldb96.pdf) | No undirected cycle, no pair of sites that copy both ways | The same theorem, for copies |
| [Breitbart 1999](https://doi.org/10.1145/304182.304191) | No directed cycle, if updates are relayed along a tree or ordered by timestamps | Weaker premise: it allows cuts that law 7 rejects |
| [Chopping 1995](https://doi.org/10.1145/211414.211427) | No cycle with both sibling and conflict edges; rollback only in the first piece | Rejects a step with a reaction if each conflicts with a second run of itself. The rollback rule is why a reaction cannot refuse |
| [Trigger-Aware-Finechop 2026](https://arxiv.org/abs/2612.02127) | As chopping, counting the conflicts of triggers | Reactions are triggers; order is not used |
| [Lynx 2013](https://doi.org/10.1145/2517349.2522729) | As chopping, but derived tables are exempt: chains from one server keep their order | Same mechanism |
| [Callas 2015](https://doi.org/10.1145/2815400.2815430) | Tables visited in one global rank, dependencies tracked at run time | Cuts more, but the pieces coordinate |
| [CoSplit 2021](https://doi.org/10.1145/3453483.3454112) | Owned or commuting state, inferred from contract code | Law 7 needs order instead of commuting |
| [Invariant confluence 2014](https://doi.org/10.14778/2735508.2735509) | Merged states keep the invariants | Law 7 keeps the serial result, and needs order |

What remains is small: one ordered message per step instead of old versions under a common clock, and the possible cuts listed from the
declarations of modules. CoSplit does this for one contract, Lynx for the chains of one application.

### 3.3 One definition and one judge from circuit to service

One definition, one set of answers and one trace format; the program is written by hand for each level. This is an artifact without a
theorem. Systems that run one source at several levels: BCL, [Lime](https://doi.org/10.1145/1869459.1869469) (CPU and FPGA),
[Emu](https://www.usenix.org/conference/atc17/technical-sessions/presentation/sultana) (one C# service on CPU, simulated network and FPGA),
Legion (CPU and GPU). [Elle](https://doi.org/10.14778/3430915.3430918) is one checker for many databases. The claim covers a level only if
its reference passes [`conformance/`](../conformance). The circuit has passed only in an interpreter that is not in the repository, so it is
not covered until CI has run it.

### 3.4 One declaration, five reports

Uses, contention, cuts, repeat permission and breaking changes come from one manifest. Kotlin and C derive it from the declarations that
they run; for the other levels it is a file that the judge compares with the trace. Each report exists alone: Bevy lists conflicts, StarPU
excludes tasks from its retry, CoSplit lists cuts, [Santos and Rito Silva](https://doi.org/10.1109/ICSA47634.2020.00024) coupling from reads
and writes, [Buf](https://buf.build/docs/breaking/) breaking changes. No tool found gives all five. This is a convenience, not an idea.

### 3.5 Not claimed

- A new thing taken away. Martin's [test](https://blog.cleancoder.com/uncle-bob/2012/12/19/Three-Paradigms.html) is that a paradigm removes
  something. Jade, RTIC and Soroban already remove undeclared access.
- A new kind of paradigm. Ballarch fits Van Roy's broad [definition](https://webperso.info.ucl.ac.be/~pvr/VanRoyChapter.pdf), an approach
  built on coherent principles, and its family is known, for example as the sequential task flow of
  [StarPU](https://doi.org/10.1109/TPDS.2017.2766064). The name *footprint programming* was not found in use. The noun is from
  [separation logic](https://doi.org/10.1145/3211968); for a declared list of keys with their access it is already the word of Soroban
  (section 2). *Access-oriented programming* is [taken](https://doi.org/10.1109/MS.1986.232428): there, reading or writing a value runs
  code.
- Additive extension. [Katz 2006](https://doi.org/10.1007/11687061_4) has both forms: *spectative* aspects change only their own state,
  *regulative* ones only prevent or delay steps. [Observers](https://www.cs.ucf.edu/~leavens/FOAL/papers-2002/TR.pdf) and
  [Harmless Advice](https://doi.org/10.1145/1111037.1111071) are close to reactions.
  [Feature-oriented programming](https://doi.org/10.1007/BFb0053389) needs extra code for each pair of features that interact.

## 4. Compared with

| | Guarantees | Leaves to the programmer | Prefer it when |
|---|---|---|---|
| [Clean Architecture](https://blog.cleancoder.com/uncle-bob/2012/08/13/the-clean-architecture.html) | "source code dependencies can only point inwards", so business rules build and test without UI, database or framework. Ballarch does not give this: a step names the library that runs it. Rules can stay free of it as plain functions that the decisions call | Transactions, order, retries. A careful program handles them in an outer layer and is as correct; the rule cannot tell | Rules are rich, frameworks change, little state is contended |
| [Hexagonal](https://alistair.cockburn.us/hexagonal-architecture/) | The application runs without its devices, driven by users or tests alike | The same | Many ways in and out of one application |
| Actors ([Akka](https://doc.akka.io/libraries/akka-core/current/general/message-delivery-reliability.html)) | One message at a time per actor; order per pair of actors | Changes across actors; lost messages; a hot actor | Many independent entities on many machines |
| Durable execution ([DBOS](https://docs.dbos.dev/golang/tutorials/transaction-tutorial), [Restate](https://docs.restate.dev/foundations/key-concepts), Temporal) | A program with many steps continues after a crash; DBOS and Restate also keep state and progress together and remember answers to keys | Which steps may overlap, which effect outside may be repeated | Long processes with many calls, written as ordinary code |
| [Event sourcing](https://martinfowler.com/eaaDev/EventSourcing.html), CQRS | Full history; state can be rebuilt | Conflicts on append, effects during replay, old event formats, stale views | The history is the product |
| Entity-component systems (Bevy) | Systems without conflicts run in parallel; compact data | Order of conflicting systems, refusals, durability, calls | Simulations of many similar things |
| [Redux](https://redux.js.org/understanding/thinking-in-redux/three-principles), MVI | One store, one action at a time, pure reducers | Requests in flight, effects, storage | The state of one user interface |
| Transactional memory ([1993](https://doi.org/10.1145/165123.165164), [2005](https://doi.org/10.1145/1065944.1065952)) | Atomic, composable blocks without declarations | Effects that cannot be undone, hot data, durability | The cells are known only while computing |
