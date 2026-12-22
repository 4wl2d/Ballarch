import Foundation

setvbuf(stdout, nil, _IOLBF, 0)
var failed = false
func check(_ ok: Bool, _ what: String) { print(ok ? "ok    " : "FAILED", what); failed = failed || !ok }

struct Seeded {                                                      // SplitMix64
  var state: UInt64
  mutating func below(_ n: Int) -> UInt32 {
    state &+= 0x9E37_79B9_7F4A_7C15
    var z = (state ^ (state >> 30)) &* 0xBF58_476D_1CE4_E5B9
    z = (z ^ (z >> 27)) &* 0x94D0_49BB_1331_11EB
    return UInt32((z ^ (z >> 31)) % UInt64(n))
  }
}

/// For each step, the longest chain of waits that ends in it, counted in steps. With the log of a run as `oneCopy`, the change of an
/// accepted step also stays out of its cell until every earlier step that sees the cell has decided. With `conflicts`, every pair
/// that is not free counts as a wait.
func chain(_ p: Program, _ steps: [Step], _ accounts: Int, oneCopy: [Log]? = nil, conflicts: Bool = false) -> [UInt32] {
  func blocks(_ earlier: Access, _ later: Access) -> Bool { conflicts ? relation(earlier, later) != .free : relation(earlier, later) == .wait }
  let blockers = Access.allCases.map { later in Access.allCases.filter { blocks($0, later) }.map { Int($0.rawValue) } }
  var top = [SIMD4<UInt32>](repeating: .zero, count: accounts * p.kinds.count)   // for each cell and access
  return steps.enumerated().map { i, s in
    let entries = p.table[Int(s.op)].map { (Int($0.access.rawValue), cell(s, $0, accounts)) }
    let length = 1 + (entries.flatMap { access, c in blockers[access].map { top[c][$0] } }.max() ?? 0)
    for (access, c) in entries { top[c][access] = max(top[c][access], length) }
    if let oneCopy, oneCopy[i].status == 0 {
      for (access, c) in entries where access != 0 { top[c][access] = max(top[c][access], top[c][0], top[c][3]) }
    }
    return length
  }
}

/// The program with a coarser declaration (law 3): every access that `change` picks is an update.
func coarse(_ p: Program, _ change: (Entry) -> Bool = { _ in true }) -> Program {
  var p = p
  p.table = p.table.map { $0.map { e in var e = e; if change(e) { e.access = .update }; return e } }
  return p
}

/// A program, its input, and a loop that does the same on the CPU, one step after another.
struct Trial { var program: Program, steps: [Step], start: [UInt32], loop: ([Step], inout [UInt32]) -> [(UInt32, UInt32)] }
func agrees(_ batch: Batch, _ t: Trial) -> Bool {
  var cells = t.start
  let answers = t.loop(t.steps, &cells)
  return cells == batch.cells && zip(answers, batch.log).allSatisfy { $0 == ($1.status, $1.reply) }
}

func randomSteps(_ r: inout Seeded, ops: Int, accounts: Int) -> [Step] {
  let hot = accounts > 1000 ? 0 : r.below(4)                         // 1: one payee, 2: one payer, 3: often a = b
  return (0..<(accounts > 1000 ? 100_000 : 1 + r.below(3000))).map { _ in
    var s = Step(op: r.below(ops), a: r.below(accounts), b: r.below(accounts), n: r.below(60))
    if hot == 1 { s.b = 0 } else if hot == 2 { s.a = 0 } else if hot == 3 && s.n % 2 == 0 { s.b = s.a }
    return s
  }
}
func randomLedger(_ seed: Int) -> Trial {
  var r = Seeded(state: UInt64(seed))
  let accounts = [1, 2, 5, 16, 100, 1000, 20_000][seed % 7]
  return Trial(program: ledger, steps: randomSteps(&r, ops: 5, accounts: accounts),
               start: (0..<3 * accounts).map { $0 < 2 * accounts ? r.below(120) : 0 }, loop: ledgerLoop)
}

/// Random footprint tables. In the ledger no step that sets, or that only reads, waits for another cell, so two of the orders in 4.1
/// cannot go wrong there: a read before an update, and a set before a merge.
let mixer = """
  uint decision(Step s, uint4 saw, thread uint4& put, thread uint& reply) {
    reply = (((s.n * 31 + saw[0]) * 31 + saw[1]) * 31 + saw[2]) * 31 + saw[3];
    put = (uint4(reply) >> uint4(0, 1, 2, 3)) % 1000;
    return reply % 5 == 0;
  }
  """
func randomTable(_ seed: Int) -> Trial {
  var r = Seeded(state: UInt64(seed))
  let accounts = [1, 3, 20, 300][seed % 4]
  let p = Program(kinds: ["+", "max", "+"].map { Kind(name: "", start: 0, merge: $0) }, table: (0..<4).map { _ in
    (0...r.below(4)).reduce(into: [Entry]()) { entries, _ in
      let e = Entry(Access(rawValue: r.below(4))!, Int(r.below(3)), Int(r.below(2)))
      if e.change != .store || !entries.contains(where: { $0.change == .store && $0.kind == e.kind }) { entries.append(e) }
    }
  }, decision: mixer)
  return Trial(program: p, steps: randomSteps(&r, ops: 4, accounts: accounts), start: (0..<3 * accounts).map { _ in r.below(1000) }) { steps, cells in
    steps.map { s in
      let entries = p.table[Int(s.op)].map { ($0, cell(s, $0, accounts)) }
      let h = (0..<4).reduce(s.n) { h, e in h &* 31 &+ (e < entries.count && entries[e].0.access.sees ? cells[entries[e].1] : 0) }
      if h % 5 == 0 { return (1, h) }
      for change in [Change.store, .merge] { for (i, (e, c)) in entries.enumerated() where e.change == change {
        let x = (h >> UInt32(i)) % 1000
        cells[c] = change == .store ? x : p.kinds[e.kind].merge == "+" ? cells[c] &+ x : max(cells[c], x)
      } }
      return (0, h)
    }
  }
}

struct Manifest: Decodable {
  struct Module: Decodable { var steps: [Step] }
  struct Step: Decodable { var name: String, touches: [[String: String]] }
  var modules: [Module]
}

func conform(_ m: Machine, traceTo path: String?) throws {
  func file(_ name: String) throws -> Data { try Data(contentsOf: folder.appendingPathComponent("../../conformance/" + name)) }
  func numbers(_ name: String) throws -> [[UInt32]] {
    String(decoding: try file(name), as: UTF8.self).split(separator: "\n").map { $0.split(separator: " ").map { UInt32($0)! } }
  }
  let declared = try JSONDecoder().decode(Manifest.self, from: file("ledger.json")).modules[0].steps
  let table = ledger.table.map { $0.map { ["cells": ledger.kinds[$0.kind].name, "access": "\($0.access)"] } }
  check(declared.map(\.name) == ledger.names && declared.map(\.touches) == table, "ledger.json: the footprints of \(table.count) steps")
  let steps = try numbers("ledger.in").map { Step(op: $0[0], a: $0[1], b: $0[2], n: $0[3]) }
  let batch = try m.run(ledger, steps, ledger.kinds.flatMap { [UInt32](repeating: $0.start, count: 16) })
  check(batch.log.map { [$0.status, $0.reply] } == (try numbers("ledger.out")), "ledger.out: \(steps.count) answers")
  check([batch.cells] == (try numbers("ledger.end")), "ledger.end: \(batch.cells.count) cells")
  let waits = chain(ledger, steps, 16).max()!
  check(batch.log.map(\.wave) == chain(ledger, steps, 16, oneCopy: batch.log),
        "\(batch.waves) waves, as one copy of each cell allows; the longest chain of waits has \(waits) steps")
  let unknown = [Step(op: 5, a: 0, b: 0, n: 0), Step(op: 0, a: 16, b: 0, n: 0), Step(op: 0, a: 0, b: 16, n: 0)]
  check(unknown.allSatisfy { (try? m.run(ledger, [$0], batch.cells)) == nil }, "an unknown step or account is refused before it begins")
  let unfit = [[Entry](repeating: Entry(.read, 0, 0), count: 5), [Entry(.update, 0, 0), Entry(.set, 0, 1)]]
  check(unfit.allSatisfy { entries in
    var p = ledger
    p.table[4] = entries
    do { _ = try m.run(p, steps, batch.cells); return false } catch { return "\(error)".contains("at most four entries") }
  }, "five entries in a step, or two stores to one kind, are refused with a message")
  if let path { try trace(ledger, steps, batch).write(toFile: path, atomically: true, encoding: .utf8) }
}

func testBarriers() {
  func covers(_ barriers: [[Machine.Buffer]]) -> Bool {
    let passes = Machine.wave + Machine.wave, barriers = barriers + barriers
    return passes.indices.allSatisfy { i in passes.indices[(i + 1)...].allSatisfy { j in passes[i].uses.allSatisfy { b, earlier in
      passes[j].uses.allSatisfy { $0 != b || relation(earlier, $1) == .free || barriers[(i + 1)...j].contains { $0.contains(b) } }
    } } }
  }
  let derived = Machine.barriers(relation)
  let fewer = derived.indices.flatMap { i in derived[i].map { b in var d = derived; d[i].removeAll { $0 == b }; return d } }
  check(covers(derived), "a barrier lies between any two passes that are not free on a buffer")
  check(!fewer.contains(where: covers), "mutants: without any one of the \(fewer.count) barriers this is false")
}

func test(_ m: Machine, seeds: Int) throws {
  let ledgers = (0..<seeds).map(randomLedger), updates = ledgers.map { t in var t = t; t.program = coarse(t.program); return t }
  for (what, m, trials) in [("random ledgers", m, ledgers), ("random ledgers with every access declared as update", m, updates),
                            ("random footprint tables", try Machine(mixer), (0..<seeds).map(randomTable))] {
    var wrong = 0, waves = 0, longer = 0
    for t in trials {
      let batch = try m.run(t.program, t.steps, t.start), accounts = t.start.count / 3
      if !agrees(batch, t) { wrong += 1 }
      if batch.log.map(\.wave) != chain(t.program, t.steps, accounts, oneCopy: batch.log) { waves += 1 }
      if batch.waves > chain(t.program, t.steps, accounts).max()! { longer += 1 }
    }
    check(wrong == 0, "\(seeds) \(what) equal the loop; \(wrong) differ")
    check(waves == 0, "in each, every step is in the wave that one copy of each cell allows; \(waves) differ")
    print("       \(longer) of them need more waves than their longest chain of waits")
  }
}

func mutants(seeds: Int) throws {
  func but(_ from: Access, _ to: Access) -> Relation { return { ($0, $1) == (from, to) ? .free : relation($0, $1) } }
  func edited(_ old: String, _ new: String) throws -> Machine {
    try Machine(ledger.decision, edit: { precondition($0.contains(old)); return $0.replacingOccurrences(of: old, with: new) })
  }
  // Every pair that is not free, except a set or a merge before a set: there `last` keeps the order, and the rules stay the same.
  let pairs = Access.allCases.flatMap { x in Access.allCases.map { (x, $0) } }
    .filter { Machine.rules(ledger, but($0, $1)) != Machine.rules(ledger, relation) }
  let wrong: [(String, (Int) -> Trial, () throws -> Machine)] = pairs.map { x, y in
    ("rules: \(x) is free against a later \(y)", randomTable, { try Machine(mixer, rules: but(x, y)) })
  } + [
    ("barriers: set is free against a later merge", randomLedger, { try Machine(ledger.decision, barriers: but(.set, .merge)) }),
    ("the third entry of a step is not reserved", randomLedger, { try edited("if (state != DONE) first", "if (state != DONE && e != 2) first") }),
    ("every store of a wave writes, not only the last", randomLedger, { try edited("last[c].get() == i + 1", "true") }),
    ("a step loses its merge after its own store", randomLedger, { try edited("last[c].get() <= i + 1", "last[c].get() < i + 1") }),
    ("a merge that comes too late is not dropped", randomLedger, { try edited("last[c].get() <= i + 1", "true") }),
  ]
  for (name, trial, build) in wrong {
    let m = try build()
    let seed = (0..<seeds).first { let t = trial($0); return (try? m.run(t.program, t.steps, t.start)).map { !agrees($0, t) } ?? true }
    check(seed != nil, "mutant caught by seed \(seed.map(String.init) ?? "-"): \(name)")
  }
  let t = randomLedger(0)
  for pair in [Pair.free, .order] {
    let slow = try Machine(ledger.decision, rules: { relation($0, $1) == pair ? .wait : relation($0, $1) }).run(ledger, t.steps, t.start)
    let waves = chain(ledger, t.steps, t.start.count / 3, oneCopy: slow.log)
    check(agrees(slow, t) && slow.log.map(\.wave) != waves, "mutant caught by its waves alone: rules: \(pair) pairs wait")
  }
  for (name, old, new, reason) in [
    ("decide changes a cell that it declares as read", "log[i].put(l);", "log[i].put(l); cells[0].put(0);", "no member named 'put' in 'Read<unsigned int>'"),
    ("elect looks at cells, which it does not declare", "last[c].max(i + 1);", "last[c].max(cells[c].get());", "undeclared identifier 'cells'"),
  ] {
    do { _ = try edited(old, new); check(false, "mutant compiles: \(name)") } catch { check("\(error)".contains(reason), "mutant does not compile: \(name)") }
  }
}

func bench(_ m: Machine, rounds: Int = 9) throws {
  var r = Seeded(state: 1), load = 0.0
  func pays(_ n: Int, hot: Bool) -> [Step] { (0..<n).map { _ in Step(op: 0, a: 1 + r.below(n - 1), b: hot ? 0 : r.below(n), n: r.below(60)) } }
  let n = 4096, hot = pays(n, hot: true)
  let cases: [(String, Program, [Step])] = [
    ("random payers and payees", ledger, pays(1 << 18, hot: false)),
    ("random payers and payees", ledger, pays(n, hot: false)),
    ("one payee, merge balance[b]", ledger, hot),
    ("one payee, update balance[b]", coarse(ledger) { $0.kind == 0 && $0.change == .merge }, hot),
    ("one limit, set by every step", ledger, (0..<n).map { _ in Step(op: 2, a: 0, b: 0, n: r.below(60)) }),
  ]
  var times = cases.map { _ in [[Double](), [], []] }, waves = cases.map { _ in 0 }
  for _ in 0..<rounds { for (i, (_, p, steps)) in cases.enumerated() {
    let start = [UInt32](repeating: 100, count: 3 * steps.count), clock = ContinuousClock()
    var batch: Batch!, cells = start, answers: [(UInt32, UInt32)] = []
    times[i][1].append(try clock.measure { batch = try m.run(p, steps, start) } / .milliseconds(1))
    times[i][2].append(clock.measure { answers = ledgerLoop(steps, &cells) } / .milliseconds(1))
    times[i][0].append(batch.seconds * 1000)
    guard cells == batch.cells, answers.count == steps.count else { throw Failure(why: "wrong result") }
    waves[i] = batch.waves
  } }
  getloadavg(&load, 1)
  print("\(m.device.name), load \(Int(load)), median of \(rounds) interleaved runs, times in ms")
  print("workload                         steps  conflicts   waits   waves  GPU time with host  CPU loop")
  for (i, (name, p, steps)) in cases.enumerated() {
    let counts = [steps.count] + [true, false].map { Int(chain(p, steps, steps.count, conflicts: $0).max()!) } + [waves[i]]
    let row = counts.map { String(format: "%8d", $0) } + times[i].map { String(format: "%9.3f", $0.sorted()[rounds / 2]) }
    print(name.padding(toLength: 29, withPad: " ", startingAt: 0), row.joined(separator: " "))
  }
}

do {
  let m = try Machine(ledger.decision), argument = CommandLine.arguments.dropFirst().first
  if argument == "bench" { try bench(m) } else {
    try conform(m, traceTo: argument)
    testBarriers()
    try test(m, seeds: 120)
    try mutants(seeds: 120)
  }
} catch { check(false, "\(error)") }
exit(failed ? 1 : 0)
