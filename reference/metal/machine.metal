// The passes of a wave. The host puts a macro USES_<pass> in front of this file for each pass, and the
// `decision` of the program behind it. The macro lists the buffers in the footprint of the pass, each with
// the handle of its access, so a pass that touches anything else does not compile.
#include <metal_stdlib>
using namespace metal;

// One element of a buffer. Threads of one dispatch may share an element that they set or merge, so those are atomic.
template <typename T> struct Read { T v; T get() const device { return v; } };
template <typename T> struct Update { T v; T get() const device { return v; } void put(T x) device { v = x; } };
template <typename T> struct Set { atomic<T> v; void put(T x) device { atomic_store_explicit(&v, x, memory_order_relaxed); } };
template <typename T> struct Merge {
  atomic<T> v;
  void add(T x) device { atomic_fetch_add_explicit(&v, x, memory_order_relaxed); }
  void max(T x) device { atomic_fetch_max_explicit(&v, x, memory_order_relaxed); }
  void min(T x) device { atomic_fetch_min_explicit(&v, x, memory_order_relaxed); }
};

struct Step { uint op, a, b, n; };
struct Log { uint4 saw, put; uint status, reply, wave; };           // what one step saw, did and answered
struct Rule { uint used, kind, key, sees, change, access, waits, holds; };   // one entry of the footprint table, compiled by the host
struct Args { uint accounts, wave; };
enum Change : uint { NOTHING, STORE, ADD, MAX };
enum State : uint { UNDECIDED, HELD, DONE };                        // of an entry; HELD: decided, but not yet in the cell

uint decision(Step s, uint4 saw, thread uint4& put, thread uint& reply);

#define PASS(name) kernel void name(USES_##name, device const Step* steps [[buffer(10)]], \
  constant Rule* rules [[buffer(11)]], constant Args& args [[buffer(12)]], uint t [[thread_position_in_grid]])
#define ENTRY(i, e) const Step s = steps[i]; const Rule r = rules[s.op * 4 + (e)]; \
  const uint c = r.kind * args.accounts + (r.key ? s.b : s.a), state = r.used ? open[(i) * 4 + (e)].get() : DONE;
#define EACH_ENTRY const uint i = t / 4, e = t % 4; ENTRY(i, e)

// first[4 * c + access] is the earliest step that has reserved cell c for that access.
bool reserved(device const Read<uint>* first, uint c, uint accesses, uint i) {
  for (uint y = 0; y < 4; y++) if ((accesses >> y & 1) && first[4 * c + y].get() < i) return true;
  return false;
}

PASS(clear) { EACH_ENTRY if (state != DONE) for (uint y = 0; y < 4; y++) first[4 * c + y].put(~0u); }
PASS(reserveOpen) { EACH_ENTRY if (state != DONE) first[4 * c + r.access].min(i); }
PASS(reserveUndecided) { EACH_ENTRY if (state == UNDECIDED) first[4 * c + r.access].min(i); }

PASS(decide) {
  const uint i = t;
  if (open[i * 4].get() != UNDECIDED) return;
  Log l = {};
  for (uint e = 0; e < 4; e++) {
    ENTRY(i, e)
    if (state == DONE) continue;
    if (reserved(first, c, r.waits, i)) return;
    if (r.sees) l.saw[e] = cells[c].get();
  }
  l.status = decision(steps[i], l.saw, l.put, l.reply);
  l.wave = args.wave;
  log[i].put(l);
  for (uint e = 0; e < 4; e++) { ENTRY(i, e) open[i * 4 + e].put(state != DONE && r.change && !l.status ? HELD : DONE); }
}

// Changes that no earlier undecided step holds back go to the cells: the last store, then the merges that follow it.
PASS(elect) { EACH_ENTRY if (state == HELD && r.change == STORE && !reserved(first, c, r.holds, i)) last[c].max(i + 1); }
PASS(store) {
  EACH_ENTRY
  if (state != HELD || r.change != STORE || reserved(first, c, r.holds, i)) return;
  if (last[c].get() == i + 1) cells[c].put(log[i].get().put[e]);
  open[i * 4 + e].put(DONE);
}
PASS(merge) {
  EACH_ENTRY
  if (state != HELD || r.change == STORE || reserved(first, c, r.holds, i)) return;
  const uint x = log[i].get().put[e];
  if (last[c].get() <= i + 1) { if (r.change == ADD) cells[c].add(x); else cells[c].max(x); }
  open[i * 4 + e].put(DONE);
}
