/* The decisions of a module and nothing else, for test/purity.sh. */
#include MODULE
#define KEEP(step) ba_answer keep_##step(step##_at at, step##_in in); ba_answer keep_##step(step##_at at, step##_in in) { return step(at, in); }
#ifdef BAD /* a decision that must be found out */
static uint32_t count;
uint32_t clock(void);
BA_CELLS(one, uint32_t, 1, 0, false)
#define bad_footprint(_) _(set, one, one, 0)
BA_STEP(bad, uint32_t) {
#if BAD == 1
    return accept(clock());                                   /* asks for the time */
#elif BAD == 2
    return accept(count++);                                   /* keeps state outside the cells */
#elif BAD == 3
    return accept(*(volatile const uint32_t *)0x40000000u);   /* reads a device */
#else
    return accept(*at.one.ba_sets);                           /* looks into the handle */
#endif
}
KEEP(bad)
#endif
KEEPS
