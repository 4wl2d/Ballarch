; The words of sections 2 and 4 of the specification. any.smt2 and small.smt2 include this file.
(declare-datatypes ((Access 0)) (((none) (read) (set) (merge) (update))))
(define-fun sees    ((a Access)) Bool (or (= a read) (= a update)))
(define-fun changes ((a Access)) Bool (or (= a set) (= a merge) (= a update)))

; 4.1, the three sentences.
(declare-datatypes ((Pair 0)) (((free) (order) (wait))))
(define-fun pair ((earlier Access) (later Access)) Pair
  (ite (or (= earlier none) (= later none)) free
  (ite (and (changes earlier) (sees later)) wait
  (ite (and (= earlier later) (or (= earlier read) (= earlier merge))) free
  order))))

; A step together with its input. By B2 and B3 everything it decides is a function of its view, which hides the cells
; that it does not see. The reply stands for the answer, the refusal and the calls. A step may leave a declared cell alone.
(declare-sort Step 0) (declare-sort Reply 0)
(declare-const hidden Value)
(declare-fun access  (Step Cell) Access)
(declare-fun accepts (Step State) Bool)
(declare-fun writes  (Step State Cell) Bool)
(declare-fun operand (Step State Cell) Value)
(declare-fun reply   (Step State) Reply)

(define-fun view ((s Step) (x State)) State
  (state-of (lambda ((c Cell)) (ite (sees (access s c)) (at x c) hidden))))
; What the step s, after deciding on the view v, makes of the state x.
(define-fun apply ((s Step) (v State) (x State)) State
  (state-of (lambda ((c Cell)) (ite (and (accepts s v) (writes s v c) (changes (access s c)))
    (ite (= (access s c) merge) (op c (at x c) (operand s v c)) (operand s v c))
    (at x c)))))
(define-fun run    ((s Step) (x State)) State (apply s (view s x) x))
(define-fun answer ((s Step) (x State)) Reply (reply s (view s x)))

; The premises and claims that more than one law uses.
(define-fun commutes () Bool (forall ((c Cell) (v Value) (a Value) (b Value))
  (= (op c (op c v a) b) (op c (op c v b) a))))
(define-fun all-free ((s Step) (t Step)) Bool (forall ((c Cell)) (= (pair (access s c) (access t c)) free)))
(define-fun no-wait  ((s Step) (t Step)) Bool (forall ((c Cell)) (not (= (pair (access s c) (access t c)) wait))))
; Running s and t in either order ends in the same state and gives the same replies.
(define-fun swappable ((s Step) (t Step) (x State)) Bool (and
  (= (run t (run s x)) (run s (run t x)))
  (= (answer s x) (answer s (run t x)))
  (= (answer t x) (answer t (run s x)))))
; t, the later step, decides on the state before s and its changes are applied after those of s.
(define-fun early-is-serial ((s Step) (t Step) (x State)) Bool (and
  (= (apply t (view t x) (run s x)) (run t (run s x)))
  (= (answer t x) (answer t (run s x)))))
(declare-const S Step) (declare-const T Step) (declare-const x State)
