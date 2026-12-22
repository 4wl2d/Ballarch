/*
 * What the machines cost. Every ratio is the median over rounds in which the two sides ran right after one another, so
 * that other work on the computer meets both. usage: bench LEDGER.IN [THREADS]
 */
#define _POSIX_C_SOURCE 200809L
#include "cost.c"
#include "waves.h"
#include <stdio.h>
#include <string.h>
#include <time.h>

enum { STEPS = 4096, ROUNDS = 101, WORK = 2000, HOT = 2048 };
static const ba_step steps[] = { BA_ENTRY(pay), BA_ENTRY(give), BA_ENTRY(limit), BA_ENTRY(look), BA_ENTRY(reset) };
static request batch[STEPS];
static ba_answer hand[STEPS], step[STEPS];
static ba_job job[STEPS];
static unsigned n, threads = 4;

/* One hot cell. The two steps do the same work and differ in one word of the footprint. */
#undef BA_MODULE
#define BA_MODULE hot
BA_MERGE_CELLS(total, uint32_t, 1, 0, false, add)
static uint32_t total;
BA_PLACE(total, &total)
static inline uint32_t work(uint32_t x) { /* what a real decision computes from its input */
    for (int i = 0; i < WORK; i++) x = x * 1664525u + 1013904223u;
    return x >> 16;
}
#define by_merge_footprint(_) _(merge, sum, total, 0)
BA_STEP(by_merge, request) { merge(add, at.sum, work(in.n)); return accept(0); }
#define by_update_footprint(_) _(update, sum, total, 0)
BA_STEP(by_update, request) { put(at.sum, see(at.sum) + work(in.n)); return accept(0); }
BA_RUN(by_merge)
BA_RUN(by_update)
static const ba_step hot[] = { BA_ENTRY(by_merge), BA_ENTRY(by_update) };

/* The same cell without a scheduler: an atomic add, one share per thread, and a lock. */
enum { ATOMIC, SHARES, LOCK, ADDS = 200000 };
static _Atomic uint32_t shared;
static pthread_mutex_t lock = PTHREAD_MUTEX_INITIALIZER;
static int how;
static void *adder(void *p) {
    volatile uint32_t share = 0; /* volatile: every add really happens */
    for (uint32_t i = 0; i < ADDS; i++) {
        if (how == ATOMIC) atomic_fetch_add_explicit(&shared, i, memory_order_relaxed);
        else if (how == SHARES) share += i;
        else { pthread_mutex_lock(&lock); *(volatile uint32_t *)&total += i; pthread_mutex_unlock(&lock); }
    }
    return atomic_fetch_add(&shared, share), p;
}

static double seconds(void) {
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return (double)t.tv_sec + 1e-9 * (double)t.tv_nsec;
}
static void run_by_hand(void) { for (int i = 0; i < 20; i++) by_hand(batch, hand, n); }
static void run_by_steps(void) { for (int i = 0; i < 20; i++) by_steps(batch, step, n); }
static void run_waves(unsigned with) {
    for (unsigned j = 0; j < n; j++) job[j].step = &steps[batch[j].op], job[j].in = &batch[j];
    ba_waves(job, n, cells, 48, with);
}
static void one_wave_thread(void) { for (int i = 0; i < 4; i++) run_waves(1); }
static void few_by_hand(void) { for (int i = 0; i < 4; i++) by_hand(batch, hand, n); }
static void many_wave_threads(void) { for (int i = 0; i < 4; i++) run_waves(threads); }
static unsigned waves_of_hot;
static void run_hot(int s, unsigned with) {
    for (unsigned j = 0; j < HOT; j++) job[j].step = &hot[s], job[j].in = &batch[j];
    waves_of_hot = ba_waves(job, HOT, &total, 1, with);
}
static void hot_merge(void) { run_hot(0, threads); }
static void hot_update(void) { run_hot(1, threads); }
static void hot_update_alone(void) { run_hot(1, 1); }
static void hot_merge_alone(void) { run_hot(0, 1); }
static void adds(void) {
    pthread_t t[64];
    for (unsigned i = 0; i < threads; i++) if (pthread_create(&t[i], NULL, adder, NULL)) exit(2);
    for (unsigned i = 0; i < threads; i++) pthread_join(t[i], NULL);
}
static void adds_atomic(void) { how = ATOMIC; adds(); }
static void adds_shares(void) { how = SHARES; adds(); }
static void adds_lock(void) { how = LOCK; adds(); }

static int by_value(const void *a, const void *b) { return (*(const double *)a > *(const double *)b) - (*(const double *)a < *(const double *)b); }
static void compare(const char *what, void (*a)(void), void (*b)(void), int rounds, double count) {
    double ratio[ROUNDS], time_a[ROUNDS], time_b[ROUNDS];
    a(); b();
    for (int r = 0; r < rounds; r++) {
        const double t0 = seconds(); a();
        const double t1 = seconds(); b();
        const double t2 = seconds();
        time_a[r] = t1 - t0; time_b[r] = t2 - t1; ratio[r] = time_a[r] / time_b[r];
    }
    qsort(ratio, (size_t)rounds, sizeof *ratio, by_value);
    qsort(time_a, (size_t)rounds, sizeof *ratio, by_value);
    qsort(time_b, (size_t)rounds, sizeof *ratio, by_value);
    printf("%-58s %7.2f (quartiles %.2f to %.2f)   %8.1f against %8.1f ns\n", what, ratio[rounds / 2], ratio[rounds / 4],
           ratio[3 * rounds / 4], 1e9 * time_a[rounds / 2] / count, 1e9 * time_b[rounds / 2] / count);
}

int main(int argc, char **argv) {
    FILE *f = argc > 1 ? fopen(argv[1], "r") : NULL;
    if (!f) return fprintf(stderr, "usage: bench LEDGER.IN [THREADS]\n"), 2;
    while (n < STEPS && fscanf(f, "%u %u %u %u", &batch[n].op, &batch[n].a, &batch[n].b, &batch[n].n) == 4) n++;
    fclose(f);
    if (argc > 2) threads = (unsigned)atoi(argv[2]);
    if (n < HOT || !threads || threads > 64) return fprintf(stderr, "bench: bad input\n"), 2;
    printf("%u threads; ratio, then the time of one step or one add on each side\n", threads);
    compare("a declared step / the same by hand", run_by_steps, run_by_hand, ROUNDS, 20.0 * n);
    compare("a step in waves on 1 thread / by hand", one_wave_thread, few_by_hand, ROUNDS, 4.0 * n);
    compare("a step in waves on all threads / by hand", many_wave_threads, few_by_hand, 21, 4.0 * n);
    compare("hot cell: update / merge, all threads", hot_update, hot_merge, 21, HOT);
    printf("  (the update takes %u waves", (hot_update(), waves_of_hot));
    printf(", the merge %u)\n", (hot_merge(), waves_of_hot));
    compare("hot cell: update on 1 thread / merge on all", hot_update_alone, hot_merge, 21, HOT);
    compare("hot cell: update / merge, 1 thread", hot_update_alone, hot_merge_alone, 21, HOT);
    compare("one add: lock / atomic", adds_lock, adds_atomic, 21, (double)ADDS * threads);
    compare("one add: atomic / one share per thread", adds_atomic, adds_shares, 21, (double)ADDS * threads);
    return 0;
}
