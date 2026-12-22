// The conformance program: its footprint table, its decision, and the same program as a plain loop.
private let (balance, limit, most) = (0, 1, 2), (a, b) = (0, 1)
let ledger = Program(
  kinds: [Kind(name: "bank.balance", start: 1000, merge: "+"), Kind(name: "bank.limit", start: 500), Kind(name: "bank.most", start: 0, merge: "max")],
  names: ["bank.pay", "bank.give", "bank.limit", "bank.look", "bank.reset"], refusals: ["limit", "funds"],
  table: [
    [Entry(.read, limit, a), Entry(.update, balance, a), Entry(.merge, balance, b), Entry(.merge, most, b)],
    [Entry(.merge, balance, b), Entry(.merge, most, b)],
    [Entry(.set, limit, a)],
    [Entry(.read, balance, a)],
    [Entry(.set, balance, a)],
  ],
  decision: """
    uint decision(Step s, uint4 saw, thread uint4& put, thread uint& reply) {
      put = s.n;
      if (s.op == 3) reply = saw[0];
      if (s.op != 0) return 0;
      if (s.n > saw[0]) return 1;
      if (s.n > saw[1]) return 2;
      reply = put[1] = saw[1] - s.n;
      return 0;
    }
    """)

func ledgerLoop(_ steps: [Step], _ cells: inout [UInt32]) -> [(UInt32, UInt32)] {
  let limit = cells.count / 3, most = 2 * limit                      // the balances come first
  return steps.map { s in
    let a = Int(s.a), b = Int(s.b)
    var reply: UInt32 = 0
    switch s.op {
    case 0:
      if s.n > cells[limit + a] { return (1, 0) }
      if s.n > cells[a] { return (2, 0) }
      cells[a] -= s.n
      reply = cells[a]
    case 1: break
    case 2: cells[limit + a] = s.n; return (0, 0)
    case 3: return (0, cells[a])
    default: cells[a] = s.n; return (0, 0)
    }
    cells[b] &+= s.n
    cells[most + b] = max(cells[most + b], s.n)
    return (0, reply)
  }
}

/// The trace of one batch that started from the defaults, as conformance/README.md defines it.
func trace(_ p: Program, _ steps: [Step], _ batch: Batch) -> String {
  let accounts = batch.cells.count / p.kinds.count
  func name(_ c: Int) -> String { "\"\(p.kinds[c / accounts].name)[\(c % accounts)]\"" }
  let defaults = p.kinds.map { "\"\($0.name)\":\($0.start)" }.joined(separator: ",")
  let ran = zip(steps, batch.log).map { s, l in
    let did = p.table[Int(s.op)].enumerated().flatMap { i, e in
      let c = name(cell(s, e, accounts)), kind = e.change == .store ? "set" : p.kinds[e.kind].merge
      return (e.access.sees ? ["[\"see\",\(c),\(l.saw[i])]"] : []) + (e.change == .nothing || l.status != 0 ? [] : ["[\"\(kind)\",\(c),\(l.put[i])]"])
    }.joined(separator: ",")
    let end = l.status == 0 ? "\"reply\":\(l.reply)" : "\"refused\":\"\(p.refusals[Int(l.status) - 1])\""
    return "{\"step\":\"\(p.names[Int(s.op)])\",\"do\":[\(did)],\(end)}\n"
  }.joined()
  let cells = batch.cells.enumerated().filter { $1 != p.kinds[$0 / accounts].start }.map { "\(name($0)):\($1)" }.joined(separator: ",")
  return "{\"start\":{\"defaults\":{\(defaults)},\"cells\":{},\"calls\":[]}}\n" + ran + "{\"commit\":1}\n{\"cells\":{\(cells)}}\n"
}
