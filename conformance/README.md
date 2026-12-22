# Conformance

One small program that every machine has to run with the same result, from a circuit to a service.

## The program

16 accounts, numbered from 0. All values are integers of at least 0. In `ledger.in` none exceeds 3,041, so any integer type of 16 bits or
more will do.

| Cell kind | Default | Merge |
|---|---|---|
| `balance[account]` | 1000 | `+` |
| `limit[account]` | 500 | none |
| `most[account]` | 0 | `max` |

| Step | Footprint | Decision |
|---|---|---|
| `0` pay(a, b, n) | read `limit[a]`, update `balance[a]`, merge `balance[b]`, merge `most[b]` | refuse 1 (`limit`) if n > limit; refuse 2 (`funds`) if n > balance[a]; subtract n, reply the new `balance[a]`; then add n to `balance[b]` and merge n into `most[b]` |
| `1` give(b, n) | merge `balance[b]`, merge `most[b]` | add n to `balance[b]`, merge n into `most[b]`, reply 0 |
| `2` limit(a, n) | set `limit[a]` | set it to n, reply 0 |
| `3` look(a) | read `balance[a]` | reply it |
| `4` reset(a, n) | set `balance[a]` | set it to n, reply 0 |

If a = b, both changes of `pay` apply to one cell: the balance stays as it was, and the reply is the value after the subtraction.
Each of the 16 pairs of accesses meets on one balance. `look` and `reset` touch nothing else, so no other cell ever delays them. A machine
that starts steps early therefore passes even if it treats a `set` after a `set`, or an `update` after a `read`, as free. It needs its
own test for these two, as [`metal/`](../reference/metal) and [`c/`](../reference/c) have.

## The files

- `ledger.in`: one step per line, `op a b n`. An operand that a step does not use is 0.
- `ledger.out`: the answer to each step, `status reply`. Status 0 is accepted; a refusal has reply 0.
- `ledger.end`: the final cells: 16 balances, 16 limits, 16 values of `most`.
- `ledger.json`: the manifest of the program. In a trace its module is `bank`: `bank.pay`, `bank.balance[3]`.
- `ledger.py`: the definition, which writes the other four.

A machine conforms if it takes the steps in the order of the file as its commit order, gives these answers and ends with these cells,
**and** if the judge accepts the trace. The first says that the machine computes the right thing, the second that it did so for the
right reason. A machine that chooses its own commit order is checked by the judge alone.

```bash
python3 tools/ballarch.py judge TRACE --manifest conformance/ledger.json
```

Any other step is refused by the machine before it begins, with a status other than 0, 1 and 2, and is not in the trace. `ledger.in` has
none.

## The trace

One JSON object per line, in commit order.

| Line | Meaning |
|---|---|
| `{"start":{"defaults":{"bank.balance":1000},"cells":{"bank.balance[3]":7},"calls":[8]},"time":0}` | First line, and again after each restart. Default per kind, the cells that differ from it, and the open calls, also those whose outcome waits for its step. `calls` may be left out if there are none |
| `{"step":"bank.pay","do":[…],"reply":930}` | A step was accepted. `do` lists what it did, in order, with its guards, included steps and reactions. A reaction that failed leaves nothing |
| `{"step":"bank.pay","do":[…],"refused":"funds"}` | A step was refused. Its changes do not count, what it saw does. `"fault"` instead of `"refused"`: the step failed, or it received an outcome and refused it |
| `{"step":"bank.pay","key":"order-1","do":[],"reply":930}` | With a key, which includes the caller if callers have keys of their own. A repeat has an empty `do` and the answer that was kept. A key that comes with another input is refused by the machine and writes no line |
| `{"forget":["bank.pay","order-1"]}` | The machine dropped the answer that it kept for this key |
| `{"step":"bank.look","at":17,"do":[…],"reply":5}` | A step that only reads ran on the state after commit 17 |
| `{"commit":17,"time":5000}` | All steps since the last commit line are final, and so are the outcomes that they received, also if the step failed |
| `{"send":8,"attempt":1,"time":5040}` | An attempt of call 8 begins. The line comes after the commit line of the step that made the call |
| `{"not":8}` | The target answered that the last attempt had no effect and that another may succeed |
| `{"end":8,"outcome":"Done"}` | The call ends, or `"Time"` for a timer. The step that receives the outcome is the next line. If several attempts were open, the judge takes the last one as answered |
| `{"effect":8}` | Written by a test target: the effect of call 8 really happened, once per line. On one target, no effect may come after that of a later call, unless the access is `merge` |
| `{"cells":{…}}` | Last line, optional: the cells that differ from their default |

`time` is in milliseconds on one clock, does not go back between two restarts, and may be left out if no port has `keyFor` or `linger`. If it goes back at a restart, the clock of the
machine had stopped, and the judge applies the rules of [section 7](../spec/ballarch.md#7-calls) for that case. A clock that stopped and went on from the same time does not show.

| Entry of `do` | Meaning |
|---|---|
| `["see","bank.balance[3]",1000]` | It saw this value. The judge cannot find a `see` that is missing |
| `["set","bank.balance[3]",970]` | It changed the cell to this value |
| `["+","bank.balance[4]",30]` | It merged this operand. The first item is the name of the operator |
| `["all","bank.balance",{"bank.balance[3]":7}]` | It saw all cells of a kind that differ from the default |
| `["all","mail.sent[ann/",{"mail.sent[ann/3]":"hi"}]` | The same for one group, whose cells have names with this beginning |
| `["call",8,{"port":"charge","access":"update","repeats":false,"to":null,"key":"order-1"}]` | It made call 8. `to` names the target within the port. With null the call has a target of its own, and no order to keep |
| `["later",9]` | It set timer 9 |

## The manifest

`{"modules":[{"name","uses","cells","steps"}]}`. A field that is left out has the value in brackets.

| Of a cell kind | Meaning |
|---|---|
| `name`, `key`, `value`, `default` | The types are text. They should show the fields of a stored type, so that `diff` finds a change |
| `durable` (true), `merge` (null), `repeats` (false) | The name of the operator, and whether `(v ∘ a) ∘ a = v ∘ a` |

| Of a step | Meaning |
|---|---|
| `name`, `role` (plain), `of` (null) | `plain`, `guard` or `reaction`, and the step that the last two attach to |
| `input`, `reply` | Types, as text. Optional |
| `touches` | `{"cells","access"}`; with `"all":true` it sees the whole kind, with `"all":false` one group; with `"from":"input"` every accepted run makes this change, and its key and operand come from the input alone |
| `includes`, `later` | Names of steps |
| `calls` | `{"port","access","repeats","keyFor","linger","lookup","then"}`, times in milliseconds. `keyFor` and `linger` are 0 if left out; for `linger` that promises that no request arrives late. `repeats` says the same of the target as of a cell kind, and matters only for `merge` |

`uses` is for readers; the tool derives it from the steps. The judge does not compare the reason of a refusal with anything, and computes `+`
without a limit, so it rejects a trace in which `+` wraps.
