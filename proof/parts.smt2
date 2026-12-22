; A step of two parts: P, and then Q, which gets the reply of P as input and works on the values that P left.
; If one of them refuses, nothing happens. combine.smt2 includes this file.
(declare-const P Step) (declare-fun Q (Reply) Step) (declare-fun accessQ (Cell) Access)
(assert (forall ((r Reply) (c Cell)) (= (access (Q r) c) (accessQ c))))
(define-fun Q-of ((x State)) Step (Q (answer P x)))
(define-fun both ((x State)) Bool (and (accepts P (view P x)) (accepts (Q-of x) (view (Q-of x) (run P x)))))
(define-fun run-PQ ((x State)) State (ite (both x) (run (Q-of x) (run P x)) x))
(define-fun answer-PQ ((x State)) Reply (ite (accepts P (view P x)) (answer (Q-of x) (run P x)) (answer P x)))

; What the machine is told about the whole step.
(declare-fun told (Cell) Access)
(define-fun combine ((a Access) (b Access)) Access (ite (= a none) b (ite (= b none) a (ite (= a b) a update))))
(define-fun rule () Bool (forall ((c Cell)) (= (told c) (combine (access P c) (accessQ c)))))
(define-fun free-of-T () Bool (forall ((c Cell)) (= (pair (told c) (access T c)) free)))
(define-fun swappable-PQ () Bool (and (= (run T (run-PQ x)) (run-PQ (run T x)))
  (= (answer-PQ x) (answer-PQ (run T x))) (= (answer T x) (answer T (run-PQ x)))))
(define-fun again-PQ () Bool (and (= (run-PQ (run-PQ x)) (run-PQ x)) (= (answer-PQ (run-PQ x)) (answer-PQ x))))
; Every access allows a second run at once (4.2): the merges are idempotent and nothing is an update.
(define-fun idempotent () Bool (forall ((c Cell) (v Value) (a Value))
  (=> (= (told c) merge) (= (op c (op c v a) a) (op c v a)))))
(define-fun may-repeat () Bool (forall ((c Cell)) (not (= (told c) update))))
