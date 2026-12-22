/* Programs that must not compile. Case 0 must; test/refused.sh compiles each case and looks for the text behind `//!`. */
#include "ballarch.h"
#define BA_MODULE shop
typedef struct { uint32_t a, n; } request;
BA_CELLS(price, uint32_t, 4, 0, true)
BA_MERGE_CELLS(stock, uint32_t, 4, 0, true, add)
BA_PORT(mail, update, false, 1000, 0)

#define sell_footprint(_) \
    _(read, price, price, in.a) _(set, last, price, in.a) _(merge, sold, stock, in.a) _(update, stock, stock, in.a) _(calls, mail, mail, sell)
BA_STEP(sell, request) {
#if CASE == 0
    put(at.last, see(at.price) + 1); merge(add, at.sold, in.n); put(at.stock, see(at.stock) - in.n); call(at.mail, 1, 2);
#elif CASE == 1 // a cell that is not in the footprint
    return accept(see(at.balance)); //! no member named .balance
#elif CASE == 2 // looks at a cell declared `set`
    return accept(see(at.last)); //! no member named .ba_sees
#elif CASE == 3 // looks at a cell declared `merge`
    return accept(see(at.sold)); //! no member named .ba_sees
#elif CASE == 4 // changes a cell declared `read`
    put(at.price, 1); //! no member named .ba_did
#elif CASE == 5 // sets a cell declared `merge`
    put(at.sold, 1); //! no member named .ba_sets
#elif CASE == 6 // merges into a cell declared `update`
    merge(add, at.stock, 1); //! no member named .ba_add
#elif CASE == 7 // merges with an operator that the kind does not have
    merge(max, at.sold, 1); //! no member named .ba_max
#elif CASE == 8 // changes a cell declared `read` behind the macros
    *at.price.ba_sees = 1; //! (read-only|const)
#elif CASE == 9 // makes a call on a line that is a cell
    call(at.last, 1, 2); //! no member named .ba_calls
#elif CASE == 10 // reaches for the storage, which gets its name later
    prices[0] = 1; //! .prices. undeclared|undeclared identifier .prices
#endif
    return accept(0);
}
static uint32_t prices[4], stocks[4];
static ba_call mail;
enum { sell_id };
BA_PLACE(price, prices)
BA_PLACE(stock, stocks)
BA_FN void *shop_mail_cell(unsigned then) { (void)then; return &mail; }
BA_RUN(sell)

#if CASE == 11 // declares `merge` on a kind without an operator
#define raise_footprint(_) _(merge, price, price, in.a)
BA_STEP(raise, request) { return accept(0); } //! shop_price_merge
#elif CASE == 12 // names a kind of another module
#undef BA_MODULE
#define BA_MODULE bank
#define peek_footprint(_) _(read, stock, stock, in.a)
BA_STEP(peek, request) { return accept(see(at.stock)); } //! bank_stock_read
#elif CASE == 13 // an access that does not exist
#define pop_footprint(_) _(append, price, price, in.a)
BA_STEP(pop, request) { return accept(0); } //! shop_price_append
#elif CASE == 14 // floating-point +, which rounds by the order
BA_MERGE_CELLS(total, float, 4, 0, true, add) //! merge needs an unsigned type
#endif

int main(void) { const request in = { 0 }; return (int)sell_run(&in).status; }
