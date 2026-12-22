; Two cells of two bits, merged with +: the premises and witnesses are found here, so each of them is a concrete program.
(set-option :timeout 20000)
(declare-datatypes ((Cell 0)) (((p) (q))))
(define-sort Value () (_ BitVec 2))
(define-fun op ((c Cell) (v Value) (a Value)) Value (bvadd v a))
(declare-datatypes ((State 0)) (((state (at-p Value) (at-q Value)))))
(define-fun at ((x State) (c Cell)) Value (ite (= c p) (at-p x) (at-q x)))
(define-fun state-of ((f (Array Cell Value))) State (state (select f p) (select f q)))
(include "steps.smt2")
