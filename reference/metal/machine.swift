import Foundation
import Metal

// Section 4 of the specification.
enum Access: UInt32, CaseIterable {
  case read, set, merge, update
  var sees: Bool { self == .read || self == .update }
  var changes: Bool { self != .read }
}
enum Pair { case free, order, wait }
typealias Relation = (_ earlier: Access, _ later: Access) -> Pair

func relation(_ earlier: Access, _ later: Access) -> Pair {
  if earlier.changes && later.sees { return .wait }
  return earlier == later && (earlier == .read || earlier == .merge) ? .free : .order
}

struct Kind { var name: String, start: UInt32, merge = "" }
enum Change { case nothing, store, merge }
/// One entry of a footprint: the declared access, and what the decision does with the cell. A coarser declaration
/// (law 3) replaces only the first. `key` is the operand that names the cell: 0 for a, 1 for b.
struct Entry {
  var kind: Int, key: Int, access: Access, change: Change
  init(_ access: Access, _ kind: Int, _ key: Int) {
    (self.kind, self.key, self.access, change) = (kind, key, access, !access.changes ? .nothing : access == .merge ? .merge : .store)
  }
}
/// A program: the footprint table, with up to four entries for each step, and the decision in the language of the machine.
struct Program { var kinds: [Kind], names: [String] = [], refusals: [String] = [], table: [[Entry]], decision: String }

// These have the same layout in machine.metal.
struct Step { var op, a, b, n: UInt32 }
struct Log { var saw, put: SIMD4<UInt32>, status, reply, wave: UInt32 }
struct Rule: Equatable { var used, kind, key, sees, change, access, waits, holds: UInt32 }

struct Batch { var log: [Log], cells: [UInt32], waves: Int, seconds: Double }
struct Failure: Error { var why: String }
let folder = URL(fileURLWithPath: #filePath).absoluteURL.deletingLastPathComponent()

func cell(_ s: Step, _ e: Entry, _ accounts: Int) -> Int { e.kind * accounts + Int(e.key == 0 ? s.a : s.b) }

final class Machine {
  enum Buffer: Int { case open, first, last, cells, log }

  /// The footprint of each pass over the buffers, in the order of a wave.
  static let wave: [(name: String, uses: [(Buffer, Access)])] = [
    ("clear", [(.open, .read), (.first, .set)]),
    ("reserveOpen", [(.open, .read), (.first, .merge)]),
    ("decide", [(.first, .read), (.cells, .read), (.open, .update), (.log, .update)]),
    ("clear", [(.open, .read), (.first, .set)]),
    ("reserveUndecided", [(.open, .read), (.first, .merge)]),
    ("elect", [(.open, .read), (.first, .read), (.last, .merge)]),
    ("store", [(.first, .read), (.last, .read), (.log, .read), (.cells, .set), (.open, .update)]),
    ("merge", [(.first, .read), (.last, .read), (.log, .read), (.cells, .merge), (.open, .update)]),
  ]

  /// A pass needs a barrier on a buffer if a pass since the last barrier on it has an access that is not free with its own.
  static func barriers(_ relation: Relation) -> [[Buffer]] {
    var since: [Buffer: [Access]] = [:], result: [[Buffer]] = []
    for pass in wave + wave {                                        // the second round also sees the end of the first
      let stale = pass.uses.filter { b, later in since[b, default: []].contains { relation($0, later) != .free } }.map(\.0)
      for b in stale { since[b] = [] }
      for (b, access) in pass.uses { since[b, default: []].append(access) }
      result.append(stale)
    }
    return Array(result.suffix(wave.count))
  }

  /// A step has four places in `open` and in its log, and two stores of one step must not meet in one cell.
  static func fits(_ entries: [Entry]) -> Bool {
    let stores = entries.filter { $0.change == .store }
    return entries.count <= 4 && Set(stores.map(\.kind)).count == stores.count
  }

  /// `waits`: the accesses of earlier steps that must be in the cell before this step decides. `holds`: those that keep its
  /// change out of the cell afterwards. A store overwrites earlier changes that nobody has seen, so it is not held by them;
  /// when they arrive, `last` shows that they are too late.
  static func rules(_ program: Program, _ relation: Relation) -> [Rule] {
    func mask(_ test: (Access) -> Bool) -> UInt32 { Access.allCases.reduce(0) { $0 | (test($1) ? 1 << $1.rawValue : 0) } }
    return program.table.flatMap { entries in (0..<4).map { i in
      guard i < entries.count else { return Rule(used: 0, kind: 0, key: 0, sees: 0, change: 0, access: 0, waits: 0, holds: 0) }
      let e = entries[i]
      let change: UInt32 = e.change == .nothing ? 0 : e.change == .store ? 1 : program.kinds[e.kind].merge == "+" ? 2 : 3
      return Rule(used: 1, kind: UInt32(e.kind), key: UInt32(e.key), sees: e.access.sees ? 1 : 0, change: change, access: e.access.rawValue,
                  waits: mask { relation($0, e.access) == .wait },
                  holds: mask { relation($0, e.access) != .free && ($0.sees || e.change != .store) })
    } }
  }

  let device: MTLDevice, queue: MTLCommandQueue, pipelines: [MTLComputePipelineState], barriers: [[Buffer]], ruleRelation: Relation

  init(_ decision: String, rules: @escaping Relation = relation, barriers: Relation = relation, edit: (String) -> String = { $0 }) throws {
    guard let device = MTLCreateSystemDefaultDevice() ?? MTLCopyAllDevices().first else { throw Failure(why: "no Metal device") }
    let handles: [Access: String] = [.read: "const Read", .set: "Set", .merge: "Merge", .update: "Update"]
    let macros = Set(Self.wave.map { pass in
      "#define USES_\(pass.name) " + pass.uses.map { b, access in
        "device \(handles[access]!)<\(b == .log ? "Log" : "uint")>* \(b) [[buffer(\(b.rawValue))]]" }.joined(separator: ", ") + "\n" })
    let passes = try String(contentsOf: folder.appendingPathComponent("machine.metal"), encoding: .utf8)
    let library = try device.makeLibrary(source: edit(macros.joined() + passes + decision), options: nil)
    pipelines = try Self.wave.map { try device.makeComputePipelineState(function: library.makeFunction(name: $0.name)!) }
    (self.device, queue, self.barriers, ruleRelation) = (device, device.makeCommandQueue()!, Self.barriers(barriers), rules)
  }

  /// Runs the steps with their index as commit order. The return is the commit: after an error the caller still has the cells it passed.
  func run(_ program: Program, _ steps: [Step], _ cells: [UInt32]) throws -> Batch {
    guard program.table.allSatisfy(Self.fits) else {
      throw Failure(why: "a step can have at most four entries, and at most one set or update per kind")
    }
    if steps.isEmpty { return Batch(log: [], cells: cells, waves: 0, seconds: 0) }
    let accounts = cells.count / program.kinds.count
    guard steps.allSatisfy({ $0.op < program.table.count && max($0.a, $0.b) < accounts }) else { throw Failure(why: "no such step or account") }
    func empty(_ bytes: Int) -> MTLBuffer { device.makeBuffer(length: bytes)! }   // all zero
    func buffer<T: BitwiseCopyable>(_ x: [T]) -> MTLBuffer { device.makeBuffer(bytes: x, length: x.count * MemoryLayout<T>.stride)! }
    func view<T>(_ b: Buffer) -> UnsafeBufferPointer<T> {
      let memory = buffers[b.rawValue]
      return UnsafeBufferPointer(start: memory.contents().assumingMemoryBound(to: T.self), count: memory.length / MemoryLayout<T>.stride)
    }
    let rules = Self.rules(program, ruleRelation), input = buffer(steps)
    let buffers = [empty(16 * steps.count), empty(16 * cells.count), empty(4 * cells.count), buffer(cells), empty(MemoryLayout<Log>.stride * steps.count)]
    var waves = 0, chunk = 4, seconds = 0.0
    let open: UnsafeBufferPointer<UInt32> = view(.open)
    repeat {
      let commands = queue.makeCommandBuffer()!, encoder = commands.makeComputeCommandEncoder(dispatchType: .concurrent)!
      for (i, b) in buffers.enumerated() { encoder.setBuffer(b, offset: 0, index: i) }
      encoder.setBuffer(input, offset: 0, index: 10)
      encoder.setBytes(rules, length: rules.count * MemoryLayout<Rule>.stride, index: 11)
      for _ in 0..<chunk {
        waves += 1
        encoder.setBytes([UInt32(accounts), UInt32(waves)], length: 8, index: 12)
        for ((pass, pipeline), stale) in zip(zip(Self.wave, pipelines), barriers) {
          if !stale.isEmpty { encoder.memoryBarrier(resources: stale.map { buffers[$0.rawValue] }) }
          encoder.setComputePipelineState(pipeline)
          encoder.dispatchThreads(MTLSize(width: steps.count * (pass.name == "decide" ? 1 : 4), height: 1, depth: 1),
                                  threadsPerThreadgroup: MTLSize(width: pipeline.maxTotalThreadsPerThreadgroup, height: 1, depth: 1))
        }
      }
      encoder.endEncoding(); commands.commit(); commands.waitUntilCompleted()
      guard commands.status == .completed else { throw Failure(why: "the device failed: \(String(describing: commands.error))") }
      seconds += commands.gpuEndTime - commands.gpuStartTime
      chunk = min(2 * chunk, 64)
      if waves > steps.count + 128 { throw Failure(why: "stuck") }    // each wave decides at least the first open step
    } while open.contains { $0 != 2 }                                // 2: DONE
    let log: [Log] = Array(view(.log))
    return Batch(log: log, cells: Array(view(.cells)), waves: Int(log.map(\.wave).max() ?? 0), seconds: seconds)
  }
}
