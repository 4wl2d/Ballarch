; Law 3: a machine may be told more than a step touches: a wider range (none becomes anything) or update for any access.
(include "any.smt2")
(declare-fun told-S (Cell) Access) (declare-fun told-T (Cell) Access)
(define-fun wider ((told Access) (a Access)) Bool (or (= told a) (= told update) (= a none)))
(define-fun told-more () Bool (forall ((c Cell)) (and (wider (told-S c) (access S c)) (wider (told-T c) (access T c)))))
(echo "proved: steps that are free by what the machine was told can be swapped")
(push) (assert (and told-more commutes (forall ((c Cell)) (= (pair (told-S c) (told-T c)) free))))
(assert (not (swappable S T x))) (check-sat) (pop)
(echo "proved: a step that does not wait by what the machine was told can decide early")
(push) (assert (and told-more (forall ((c Cell)) (not (= (pair (told-S c) (told-T c)) wait)))))
(assert (not (early-is-serial S T x))) (check-sat) (pop)

; Section 5, resolve: a key can come from a cell, so the footprint depends on the state. (in y) is the step with its
; footprint in the state y. A key comes from a cell of the same footprint: if the cells that the step sees are equal,
; so is the footprint.
(declare-fun in (State) Step)
(define-fun keys-are-declared ((y State)) Bool (=> (= (view (in x) x) (view (in x) y)) (= (in y) (in x))))
(echo "proved: a step with keys from cells can be swapped with every step that is free in the state before both")
(push) (assert (and commutes (all-free (in x) T) (keys-are-declared (run T x))))
(assert (not (and (= (run T (run (in x) x)) (run (in (run T x)) (run T x)))
                  (= (answer (in x) x) (answer (in (run T x)) (run T x)))
                  (= (answer T x) (answer T (run (in x) x)))))) (check-sat) (pop)

(reset) (include "small.smt2")
(echo "premises: the machine is told update for a merge, and is told of a cell that is not touched")
(push) (declare-const told Step) (assert (and (= (access S p) merge) (= (access S q) none)))
(assert (and (= (access told p) update) (= (access told q) set) (= (access T p) (access T q) none) (all-free told T)))
(assert (not (= (at (run S x) p) (at x p)))) (check-sat) (pop)
(echo "witness: a machine that is told less gives a wrong result: merge for a step that reads and changes")
(push) (assert (and (= (access S p) update) (= (access T p) merge) (= (access S q) (access T q) none)))
(assert (not (= (at (run T (run S x)) p) (at (run S (run T x)) p)))) (check-sat) (pop)
(echo "witness: a key that was read before an earlier step changed it names the wrong cell")
; The step reads p. If p is 0 its footprint is that of S, which sets q, and otherwise that of M, which does not touch q.
(push) (declare-const M Step) (define-fun in ((y State)) Step (ite (= (at y p) #b00) S M))
(assert (and (= (access S p) (access M p) read) (= (access S q) set) (= (access M q) none)))
(assert (and (= (access T p) set) (= (access T q) none)))   ; T is earlier and changes p
(assert (not (= (run (in x) (run T x)) (run (in (run T x)) (run T x))))) (check-sat) (pop)
(echo "witness: a key that the step itself changes: a later step that is free by the first key decides too early")
; S updates p and then sets the cell that p names: q if p is now 0, and otherwise a third cell, which is left out here.
(push) (declare-const first Step) (assert (and (= (access S p) (access first p) update) (= (access S q) set) (= (access first q) none)))
(assert (forall ((v State)) (= (writes S v q) (= (operand S v p) #b00)))) (assert (not (= (at x p) #b00)))
(assert (and (= (access T p) none) (= (access T q) read) (all-free first T)))   ; T is later and reads q
(assert (not (= (answer T x) (answer T (run S x))))) (check-sat) (pop)
