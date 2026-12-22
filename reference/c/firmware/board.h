/* What the machine needs from the board, and what the board gets from the machine. */
#include <stdbool.h>
#include <stdint.h>

/* The board. */
uint64_t board_ms(void);                      /* a clock; without power it may run on, stop, or go back to 0 */
unsigned board_mask(unsigned level);          /* holds back interrupts of this priority and below; returns the old level */
uint32_t board_load(unsigned page, unsigned word);
void board_erase(unsigned page, unsigned word);       /* there are two pages */
void board_program(unsigned page, unsigned word, uint32_t value);
void board_send(unsigned port, uint32_t id, unsigned attempt, uint32_t request);
void board_fault(unsigned step);              /* a step that receives an outcome has failed */
_Noreturn void board_halt(void);              /* the flash holds no usable page: do not guess */
#ifdef BOARD_WATCH                            /* for the explorer; a product leaves it out */
uint32_t board_access(const char *what, const void *cell, uint32_t value); /* returns the value */
void board_decided(unsigned step, uint32_t status, uint32_t reply);
void board_ends(uint32_t id, unsigned outcome);
#endif

/* The machine. */
typedef enum { HAPPENED = 1, WILL_NOT, NOT_NOW } answer; /* what a target says about one attempt */
void feeder_start(void);                      /* first of all, after every power-up */
uint32_t feeder_run(unsigned step, uint32_t value, uint32_t *reply); /* a step that takes a request; returns its status */
void feeder_poll(void);                       /* from the main loop, at least once per millisecond */
void feeder_answer(uint32_t id, unsigned attempt, answer what);      /* from the main loop */
