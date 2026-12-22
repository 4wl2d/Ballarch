; Any number of cells, any values, any merge operator: the claims are proved here.
(set-option :timeout 20000)
(declare-sort Cell 0) (declare-sort Value 0)
(declare-fun op (Cell Value Value) Value)   ; (op c v a) is v ∘ a with the operator of the cell c
(define-sort State () (Array Cell Value))
(define-fun at ((x State) (c Cell)) Value (select x c))
(define-fun state-of ((f (Array Cell Value))) State f)
(include "steps.smt2")
