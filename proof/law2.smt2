; Law 2, the lemma: a step that waits for nothing in S decides the same on the state before S. The operator need not commute.
(include "any.smt2")
(echo "proved: a step that waits for nothing in S can decide on the state before S")
(assert (and (no-wait S T) (not (early-is-serial S T x))))
(check-sat)

(reset) (include "small.smt2")
(echo "premises: S reads q and sets p, T sets both, and swapping them would matter")
(push) (assert (and (= (access S p) set) (= (access S q) read) (= (access T p) (access T q) set) (no-wait S T)))
(assert (not (= (run T (run S x)) (run S (run T x))))) (check-sat) (pop)
(echo "witness: deciding early is wrong if T waits for S")
(push) (assert (not (early-is-serial S T x))) (check-sat) (pop)
(echo "witness: with a wait in between, two steps that do not wait for each other still take two rounds")
; S sets p, M reads p and sets q, T reads q: T decided on x is wrong, although S and T are free.
(push) (declare-const M Step)
(assert (and (= (access S p) set) (= (access M p) read) (= (access M q) set) (= (access T q) read)
             (= (access S q) (access T p) none)))
(assert (all-free S T))
(assert (not (= (answer T x) (answer T (run M (run S x)))))) (check-sat) (pop)
