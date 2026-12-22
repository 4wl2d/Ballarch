// Shared by the bench of ballarch_issuer and its device model: operations, outcomes, the fates that an attempt on
// the bus can meet, and the outcome that section 7 of the specification requires for them.
`timescale 1ns / 1ps
package tb_pkg;
    localparam logic [1:0] OP_READ = 2'd0, OP_CONFIG = 2'd1, OP_FIRE = 2'd2, OP_UNDEFINED = 2'd3;
    localparam logic [1:0] DONE = 2'd1, NOT_DONE = 2'd2, UNKNOWN = 2'd3;

    // Fates of one bus attempt. "Applied" means the device took the effect
    // (for CONFIG, unless it is a duplicate of a command id it already applied).
    // An answer "in time" arrives by the issuer's deadline, TIMEOUT + 1 edges
    // after the handshake; a late one arrives after it and within the window.
    localparam int F_OK = 0;        // accepted, applied, OK answered in time, 2 edges after the handshake
    localparam int F_LATE = 1;      // accepted, applied, OK answered late: in the cycle after the next
                                    // handshake on the bus, or at the window's end
    localparam int F_LOST = 2;      // accepted, applied, the answer is lost
    localparam int F_VANISH = 3;    // accepted, neither applied nor answered
    localparam int F_REFUSE = 4;    // accepted, refused without effect, ERR answered in time
    localparam int F_STALL = 5;     // never accepted
    localparam int F_FAST = 6;      // accepted, applied, OK answered at the first edge after the handshake
    localparam int F_DEADLINE = 7;  // accepted, applied, OK answered at the deadline, the last edge in time
    localparam int F_HOLD = 8;      // accepted only in the offer's last cycle (after TIMEOUT cycles of
                                    // waiting), applied, the answer is lost
    localparam int F_SLOW = 9;      // accepted, applied, OK answered at the end of the response window
    localparam int MAIN_FATES = 9;  // the exhaustive exploration uses fates 0..8

    function automatic string fate_name(input int f);
        case (f)
            F_OK: return "OK";
            F_LATE: return "LATE";
            F_LOST: return "LOST";
            F_VANISH: return "VANISH";
            F_REFUSE: return "REFUSE";
            F_STALL: return "STALL";
            F_FAST: return "FAST";
            F_DEADLINE: return "DEADLINE";
            F_HOLD: return "HOLD";
            F_SLOW: return "SLOW";
            default: return "?";
        endcase
    endfunction

    function automatic string kind_name(input logic [1:0] k);
        case (k)
            DONE: return "DONE";
            NOT_DONE: return "NOT_DONE";
            UNKNOWN: return "UNKNOWN";
            default: return "not made";
        endcase
    endfunction

    function automatic bit effectful(input logic [1:0] op);
        return op == OP_CONFIG || op == OP_FIRE;
    endfunction

    function automatic bit applies(input int f);
        return f == F_OK || f == F_LATE || f == F_LOST || f == F_FAST || f == F_DEADLINE || f == F_HOLD
            || f == F_SLOW;
    endfunction

    // The outcome that section 7 requires for a command whose attempts meet the
    // given fates, if an answer after the deadline of its attempt is ignored:
    // the reference against which the issuer's choice is checked.
    function automatic logic [1:0] expected_kind(input logic [1:0] op, input int f0, input int f1,
                                                 input int max_attempts);
        int f;
        if (op == OP_UNDEFINED) return NOT_DONE;       // refused without being sent
        for (int k = 1; k <= max_attempts; k++) begin
            f = k == 1 ? f0 : f1;                      // attempts after the second meet the second's fate
            case (f)
                F_STALL: return (k == 1 || op == OP_READ) ? NOT_DONE : UNKNOWN;
                F_OK, F_FAST, F_DEADLINE: return DONE;
                F_REFUSE: begin                        // covers its own attempt; for a retry of CONFIG, silence
                    if (k == 1 || op == OP_READ) return NOT_DONE;
                    if (k == max_attempts) return UNKNOWN;
                end
                default: begin                         // no answer by the deadline (LATE, LOST, VANISH, HOLD, SLOW)
                    if (!(op == OP_READ || op == OP_CONFIG) || k == max_attempts)
                        return op == OP_READ ? NOT_DONE : UNKNOWN;
                end
            endcase
        end
        return 2'd0;
    endfunction
endpackage
