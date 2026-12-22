/* SPDX-License-Identifier: Apache-2.0. Copyright (c) 2026 Vladislav Tomilov (4wl2d), https://github.com/4wl2d/Ballarch */
/*
 * Cells, footprints and steps of spec/ballarch.md in C11. bank.h is an example.
 *
 *   #define BA_MODULE bank
 *   BA_CELLS(limit, uint32_t, 16, 500, false)                   kind, type, count, default, durable
 *   BA_MERGE_CELLS(balance, uint32_t, 16, 1000, false, add)     the same, with a merge operator
 *   #define pay_footprint(_) _(read, cap, limit, in.a) ...      access, name in the step, kind, key from the input
 *   BA_STEP(pay, request) { if (in.n > see(at.cap)) return refuse(1); ... return accept(0); }
 *
 * `at` has one handle per declared line, and a handle has only the members that its access allows. An undeclared cell, or
 * a look at a `set` or `merge` cell, does not compile. BA_PLACE names the storage after the decisions, so they have no
 * other way to it. BA_RUN makes a step runnable, on the cells or on copies that a machine applies later.
 */
#ifndef BALLARCH_H
#define BALLARCH_H

#include <stdbool.h>
#include <stdint.h>

typedef enum { ba_is_read, ba_is_set, ba_is_merge, ba_is_update, ba_is_calls } ba_access;
typedef enum { BA_FREE, BA_ORDER, BA_WAIT } ba_relation;
/* A cell kind, or a port: the kind of cell that a call reaches. */
typedef struct {
    const char *module, *name, *type, *merge;       /* merge: name of the operator, or NULL */
    uint64_t initial;
    unsigned count;
    bool durable, repeats;                          /* repeats: the operator, or a request to the port, may run again */
    void (*apply)(void *cell, const void *operand); /* the operator */
    ba_access access;                               /* of a request to the port */
    uint32_t within_ms, linger_ms;                  /* the time for a call; how long an attempt without an answer may still arrive */
} ba_kind;
typedef struct { ba_access access; const ba_kind *kind; const char *key; } ba_touch; /* key: for a call, the next step */
typedef struct { uint32_t status, reply; } ba_answer;                                /* status 0: accepted */
typedef struct { const ba_kind *port; uint32_t then, request, about; bool made; } ba_call;
typedef struct {
    const char *module, *name;
    const ba_touch *touches;
    unsigned count;
    void (*cells)(const void *in, void **cell);                       /* finds the cell of each line */
    ba_answer (*on)(const void *in, void *const *cell, bool *did);    /* decides on these cells, or copies */
    ba_answer (*run)(const void *in);                                 /* decides in place; a refusal undoes all */
} ba_step;

/* Section 4: what an access means, how two of one step combine, and how two steps on one cell relate. */
static inline bool ba_sees(ba_access a) { return a == ba_is_read || a == ba_is_update; }
static inline bool ba_changes(ba_access a) { return a != ba_is_read; }
static inline ba_access ba_both(ba_access a, ba_access b) { return a == b ? a : ba_is_update; }
static inline ba_relation ba_before(ba_access earlier, ba_access later) {
    if (ba_changes(earlier) && ba_sees(later)) return BA_WAIT;
    return earlier == later && (earlier == ba_is_read || earlier == ba_is_merge) ? BA_FREE : BA_ORDER;
}

/* The words of a decision. A test may define BA_EVENT to watch every access: a function that returns the value. */
#ifndef BA_EVENT
#define BA_EVENT(what, cell, value) (value)
#endif
#define see(h) BA_EVENT("see", (h).ba_sees, *(h).ba_sees)
#define put(h, v) (*(h).ba_did = true, *(h).ba_sets = BA_EVENT("set", (h).ba_sets, (v)))
#define merge(op, h, v) (*(h).ba_did = true, *(h).ba_##op = ba_op_##op(*(h).ba_##op, BA_EVENT(ba_name_##op, (h).ba_##op, (v))))
#define call(h, what, tag) (*(h).ba_did = true, (h).ba_calls->made = true, (h).ba_calls->about = (tag), \
    (h).ba_calls->request = BA_EVENT("call", (h).ba_calls, (what)))
static inline ba_answer accept(uint32_t reply) { return (ba_answer){ 0, reply }; }
static inline ba_answer refuse(uint32_t why) { return (ba_answer){ why, 0 }; }

/* The merge operators, their names in the manifest, and whether merging twice equals merging once. */
static inline uint64_t ba_op_add(uint64_t v, uint64_t d) { return v + d; }
static inline uint64_t ba_op_or(uint64_t v, uint64_t d) { return v | d; }
static inline uint64_t ba_op_max(uint64_t v, uint64_t d) { return v > d ? v : d; }
#define ba_name_add "+"
#define ba_name_or "or"
#define ba_name_max "max"
enum { ba_repeats_add = false, ba_repeats_or = true, ba_repeats_max = true };
#define BA_FN static inline __attribute__((unused))
#define BA_ROM static const __attribute__((unused))
#define BA_ID(kind, what) BA_PASTE(BA_MODULE, kind, what)
#define BA_PASTE(module, kind, what) BA_PASTE_(module, kind, what)
#define BA_PASTE_(module, kind, what) module##_##kind##_##what
#define BA_TEXT(x) BA_TEXT_(x)
#define BA_TEXT_(x) #x

#define BA_CELLS(kind, T, n, initial, durable) BA_KIND(kind, T, n, initial, durable, 0, 0, 0)
#define BA_MERGE_CELLS(kind, T, n, initial, durable, op) \
    _Static_assert((T)-1 > (T)0, "merge needs an unsigned type: 0 must be neutral, and the order must not matter"); \
    typedef struct { T *ba_##op; bool *ba_did; } BA_ID(kind, merge); \
    BA_FN void BA_ID(kind, apply)(void *cell, const void *d) { *(T *)cell = ba_op_##op(*(T *)cell, *(const T *)d); } \
    BA_KIND(kind, T, n, initial, durable, ba_name_##op, ba_repeats_##op, BA_ID(kind, apply))
#define BA_KIND(kind, T, n, initial, durable, op, repeats, apply) \
    typedef T BA_ID(kind, type); \
    typedef struct { const T *ba_sees; } BA_ID(kind, read); \
    typedef struct { T *ba_sets; bool *ba_did; } BA_ID(kind, set); \
    typedef struct { const T *ba_sees; T *ba_sets; bool *ba_did; } BA_ID(kind, update); \
    BA_ROM ba_kind BA_ID(kind, info) = { BA_TEXT(BA_MODULE), #kind, #T, op, initial, n, durable, repeats, apply, ba_is_read, 0, 0 };
#define BA_PORT(port, access, repeats, within_ms, linger_ms) \
    typedef ba_call BA_ID(port, type); \
    typedef struct { ba_call *ba_calls; bool *ba_did; } BA_ID(port, calls); \
    BA_ROM ba_kind BA_ID(port, info) = { BA_TEXT(BA_MODULE), #port, "", 0, 0, 0, true, repeats, 0, ba_is_##access, within_ms, linger_ms };

#define BA_STEP(step, In) \
    typedef In step##_in; \
    typedef struct { step##_footprint(BA_HANDLE_) } step##_at; \
    BA_ROM ba_touch step##_touches[] = { step##_footprint(BA_TOUCH_) }; \
    BA_FN ba_answer step(const step##_at at __attribute__((unused)), const In in __attribute__((unused)))
#define BA_HANDLE_(access, name, kind, key) BA_ID(kind, access) name;
#define BA_TOUCH_(access, name, kind, key) { ba_is_##access, &BA_ID(kind, info), #key },

#define BA_PLACE(kind, array) BA_FN void *BA_ID(kind, cell)(unsigned key) { return &(array)[key]; }
#define BA_RUN(step) \
    BA_FN void step##_cells(const void *p, void **cell) { \
        const step##_in in = *(const step##_in *)p; (void)in; \
        enum { step##_footprint(BA_INDEX_) }; step##_footprint(BA_FIND_) } \
    BA_FN ba_answer step##_on(const void *p, void *const *cell, bool *did) { \
        enum { step##_footprint(BA_INDEX_) }; (void)did; \
        return step((step##_at){ step##_footprint(BA_BIND_) }, *(const step##_in *)p); } \
    BA_FN ba_answer step##_run(const void *p) { \
        enum { step##_footprint(BA_INDEX_) ba_n }; void *cell[ba_n]; bool did[ba_n]; \
        step##_cells(p, cell); step##_footprint(BA_SAVE_) \
        const ba_answer r = step##_on(p, cell, did); \
        if (r.status) { step##_footprint(BA_UNDO_) } \
        return r; }
#define BA_ENTRY(step) { BA_TEXT(BA_MODULE), #step, step##_touches, sizeof step##_touches / sizeof(ba_touch), step##_cells, step##_on, step##_run }
#define BA_INDEX_(access, name, kind, key) ba_i_##name,
#define BA_FIND_(access, name, kind, key) cell[ba_i_##name] = BA_ID(kind, cell)(BA_KEY_##access(key));
#define BA_BIND_(access, name, kind, key) .name = BA_AS_##access(cell[ba_i_##name], &did[ba_i_##name]),
#define BA_SAVE_(access, name, kind, key) const BA_ID(kind, type) ba_old_##name = *(BA_ID(kind, type) *)cell[ba_i_##name];
#define BA_UNDO_(access, name, kind, key) if (ba_is_##access != ba_is_read) *(BA_ID(kind, type) *)cell[ba_i_##name] = ba_old_##name;
#define BA_KEY_read(key) key
#define BA_KEY_set(key) key
#define BA_KEY_merge(key) key
#define BA_KEY_update(key) key
#define BA_KEY_calls(then) then##_id
#define BA_AS_read(c, d) { c }
#define BA_AS_set(c, d) { c, d }
#define BA_AS_merge(c, d) { c, d }
#define BA_AS_update(c, d) { c, c, d }
#define BA_AS_calls(c, d) { c, d }

#endif
