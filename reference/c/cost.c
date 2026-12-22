/* One batch of the conformance program, with the declared steps and by hand. No library, so it also compiles for a bare target. */
#include "bank.h"

static uint32_t cells[48];
BA_PLACE(balance, cells)
BA_PLACE(limit, cells + 16)
BA_PLACE(most, cells + 32)
BA_RUN(pay)
BA_RUN(give)
BA_RUN(limit)
BA_RUN(look)
BA_RUN(reset)

void by_steps(const request *in, ba_answer *out, unsigned n);
void by_hand(const request *in, ba_answer *out, unsigned n);

#ifndef ONLY_BY_HAND
void by_steps(const request *in, ba_answer *out, unsigned n) {
    for (unsigned i = 0; i < n; i++) switch (in[i].op) {
        case 0: out[i] = pay_run(&in[i]); break;
        case 1: out[i] = give_run(&in[i]); break;
        case 2: out[i] = limit_run(&in[i]); break;
        case 3: out[i] = look_run(&in[i]); break;
        default: out[i] = reset_run(&in[i]);
    }
}
#endif
#ifndef ONLY_BY_STEPS
void by_hand(const request *in, ba_answer *out, unsigned n) {
    uint32_t *const balance = cells, *const limits = cells + 16, *const most = cells + 32;
    for (unsigned i = 0; i < n; i++) {
        const request r = in[i];
        ba_answer a = { 0, 0 };
        switch (r.op) {
        case 0:
            if (r.n > limits[r.a]) { a.status = OVER_LIMIT; break; }
            if (r.n > balance[r.a]) { a.status = NO_FUNDS; break; }
            a.reply = balance[r.a] -= r.n;
            balance[r.b] += r.n;
            if (r.n > most[r.b]) most[r.b] = r.n;
            break;
        case 1:
            balance[r.b] += r.n;
            if (r.n > most[r.b]) most[r.b] = r.n;
            break;
        case 2: limits[r.a] = r.n; break;
        case 3: a.reply = balance[r.a]; break;
        default: balance[r.a] = r.n;
        }
        out[i] = a;
    }
}
#endif
