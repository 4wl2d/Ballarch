; Law 5: the repeat table of 4.2, and keys. S runs at x, any number of other steps T run after it, and then S runs again.
(include "any.smt2")
; v ∘ a ∘ a = v ∘ a for the cells that S merges into: max, min, or, union.
(define-fun idempotent () Bool (forall ((c Cell) (v Value) (a Value))
  (=> (= (access S c) merge) (= (op c (op c v a) a) (op c v a)))))
(define-fun no-update () Bool (forall ((c Cell)) (not (= (access S c) update))))
(define-fun again-changes-nothing ((s State)) Bool (= (run S s) s))
; Where S sets, nobody else changed the cell since; where it merges, nothing but merges did.
(define-fun as-the-table-says ((c Cell)) Bool
  (=> (and (changes (access S c)) (changes (access T c))) (= (access S c) (access T c) merge)))
; What S changes comes from its input alone: it is the same on the two views that the proof needs. The reply may differ.
(define-fun from-input ((v State) (w State) (c Cell)) Bool
  (and (= (accepts S v) (accepts S w)) (= (writes S v c) (writes S w c)) (= (operand S v c) (operand S w c))))

(echo "proved: now: read, set and an idempotent merge can run again, with the same answer, even if S reads its operands")
(push) (assert (and no-update idempotent))
(assert (not (and (again-changes-nothing (run S x)) (= (answer S (run S x)) (answer S x))))) (check-sat) (pop)
; For late runs, "running S again changes nothing" is an invariant: the claim above starts it, and every T keeps it. It says
; that two states are equal, which holds if every cell is, so it is proved for one cell c that can be any.
(declare-const c Cell)
(echo "proved: late: they still can under the conditions of the table, if what S changes comes from its input alone")
(push) (assert (and commutes (as-the-table-says c) (from-input (view S x) (view S (run T x)) c)))
(assert (= (at (run S x) c) (at x c))) (assert (not (= (at (run S (run T x)) c) (at (run T x) c)))) (check-sat) (pop)

; Keys: the step O is S with a key. It keeps the full answer in the cell k, which no other step touches, and looks there first.
(declare-const k Cell) (declare-const absent Value) (declare-fun kept (Reply) Value)
(define-fun O ((s State)) State (ite (= (at s k) absent) (store (run S s) k (kept (answer S s))) s))
(define-fun O-answer ((s State)) Value (ite (= (at s k) absent) (kept (answer S s)) (at s k)))
(assert (and (= (access T k) none) (forall ((r Reply)) (not (= (kept r) absent)))))
(echo "proved: a step with a key keeps its answer, and every other step leaves it there")
(push) (assert (not (and (= (at (O x) k) (O-answer x)) (not (= (at (O x) k) absent)) (= (at (run T x) k) (at x k)))))
(check-sat) (pop)
(echo "proved: while it is kept, the same key changes nothing and gives the same answer")
(push) (assert (not (= (at x k) absent)))
(assert (not (and (= (O x) x) (= (O-answer x) (at x k))))) (check-sat) (pop)

(reset) (include "small.smt2")   ; the merge is +
(echo "premises: S sets p to what it reads in q, T sees p and changes nothing; both S and T do something")
(push) (assert (and (= (access S p) set) (= (access S q) read) (= (access T p) read) (= (access T q) none)))
(assert (and (not (= (run S x) x)) (not (= (answer T x) (answer T (run S x)))))) (check-sat) (pop)
(define-fun again-changes ((s State)) Bool (not (= (run S s) s)))
(assert (= (access S q) (access T q) none))
(echo "witness: merge with + cannot run again now")
(push) (assert (= (access S p) merge)) (assert (again-changes (run S x))) (check-sat) (pop)
(echo "witness: update cannot run again now")
(push) (assert (= (access S p) update)) (assert (again-changes (run S x))) (check-sat) (pop)
(echo "witness: set cannot run again late if another step set the cell since")
(push) (assert (= (access S p) (access T p) set)) (assert (again-changes (run T (run S x)))) (check-sat) (pop)
(reset) (include "small.smt2")
(echo "witness: a set of a value that S reads elsewhere cannot run again late if another step changed that value")
(push) (assert (and (= (access S p) set) (= (access S q) read) (= (access T p) none) (= (access T q) set)))
(assert (not (= (run S (run T (run S x))) (run T (run S x))))) (check-sat) (pop)
(echo "witness: a step that sets what its input says, and a guard on it that reads q: refused first, it changes a cell when it comes late")
(push) (declare-const G Step) (assert (= (access S q) (access G p) (access T p) none))
(assert (and (= (access S p) (access T q) set) (= (access G q) read)))
(define-fun S-with-G ((s State)) State (ite (accepts G (view G s)) (run S s) s))
(assert (= (S-with-G x) x)) (assert (not (= (S-with-G (run T x)) (run T x)))) (check-sat) (pop)
(echo "witness: S sets p to what it reads in q, and a reaction to a step that it includes sets q: S cannot run again now")
(push) (declare-const R Step) (assert (and (= (access S p) (access R q) set) (= (access S q) read) (= (access R p) none)))
(define-fun S-with-R ((s State)) State (run R (run S s)))
(assert (not (= (S-with-R (S-with-R x)) (S-with-R x)))) (check-sat) (pop)
(echo "witness: an answer that is kept only for accepted steps: refused first, accepted when the same request comes again")
(push) (assert (= (access S p) read))
(assert (and (not (accepts S (view S x))) (accepts S (view S (run T x))))) (check-sat) (pop)
(reset)
(declare-const tags (_ BitVec 8)) (declare-const mine (_ BitVec 8)) (declare-const fewer (_ BitVec 8))
(echo "witness: an idempotent merge cannot run again late if the cell was set since: a tag that was removed comes back")
(assert (= (bvor tags mine) tags)) (assert (not (= (bvor fewer mine) fewer))) (check-sat)
