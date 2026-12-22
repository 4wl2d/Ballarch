/* The program of conformance/README.md: cells, footprints and decisions. It names no storage and no machine. */
#include "ballarch.h"

#define BA_MODULE bank

typedef struct { uint32_t op, a, b, n; } request;
enum { OVER_LIMIT = 1, NO_FUNDS = 2 };

BA_MERGE_CELLS(balance, uint32_t, 16, 1000, false, add)
BA_CELLS(limit, uint32_t, 16, 500, false)
BA_MERGE_CELLS(most, uint32_t, 16, 0, false, max)

#define pay_footprint(_) \
    _(read, cap, limit, in.a) \
    _(update, from, balance, in.a) \
    _(merge, to, balance, in.b) \
    _(merge, top, most, in.b)
BA_STEP(pay, request) {
    if (in.n > see(at.cap)) return refuse(OVER_LIMIT);
    const uint32_t have = see(at.from);
    if (in.n > have) return refuse(NO_FUNDS);
    put(at.from, have - in.n);
    merge(add, at.to, in.n);
    merge(max, at.top, in.n);
    return accept(have - in.n);
}

#define give_footprint(_) \
    _(merge, to, balance, in.b) \
    _(merge, top, most, in.b)
BA_STEP(give, request) {
    merge(add, at.to, in.n);
    merge(max, at.top, in.n);
    return accept(0);
}

#define limit_footprint(_) \
    _(set, cap, limit, in.a)
BA_STEP(limit, request) {
    put(at.cap, in.n);
    return accept(0);
}

#define look_footprint(_) \
    _(read, now, balance, in.a)
BA_STEP(look, request) { return accept(see(at.now)); }

#define reset_footprint(_) \
    _(set, to, balance, in.a)
BA_STEP(reset, request) {
    put(at.to, in.n);
    return accept(0);
}
