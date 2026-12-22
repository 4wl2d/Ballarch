`timescale 1ns / 1ps

// The program of conformance/README.md as a circuit that runs up to LANES steps per clock edge.
//
// A cell is a register, a step is a word in a lane, the Ball is the clock domain and the commit is the
// clock edge: cells, answers and the window of open steps change together (B9). Commit order is the
// order of arrival; at one edge, lane 0 comes first.
//
// Every lane decides on the registers. If an earlier lane changes a cell that a lane sees (a wait,
// section 4.1), that lane and all behind it stay in the window for the next edge. Forwarding would
// save that edge, but it puts the subtractions and comparisons of all lanes in series; the stall needs
// one AND-OR stage per lane. All other pairs go through at the same edge:
//   read          every lane sees the registers, so it does not see a later lane
//   set, update   the last lane that writes a cell wins
//   merge         the operands go through a tree, on top of what set or update left. Those in lanes before the
//                 last set are dropped. An update drops none: it sees the cell, so it waits for an earlier merge
module ballarch_ledger #(
    parameter int LANES = 4                 // 1 to 8
) (
    input  logic                clk,
    input  logic                rst_n,
    // Steps, {n[31:0], b[3:0], a[3:0], op[2:0]} per lane. Lane k is taken at an edge at which in_valid[k]
    // and in_ready[k] are high. in_valid must not have a gap: lane k is valid only if lane k - 1 is.
    input  logic [LANES-1:0]    in_valid,
    output logic [LANES-1:0]    in_ready,
    input  logic [43*LANES-1:0] in_step,
    // Answers in the same order, without gaps. The group is taken at an edge at which out_ready is high.
    output logic [LANES-1:0]    out_valid,
    input  logic                out_ready,
    output logic [2*LANES-1:0]  out_status,
    output logic [32*LANES-1:0] out_reply,
    // The state after the last commit: 16 values each of {most, limit, balance}, account 0 lowest.
    output logic [1535:0]       cells
);
    localparam logic [2:0] PAY = 3'd0, GIVE = 3'd1, LIMIT = 3'd2, LOOK = 3'd3, RESET = 3'd4;
    localparam logic [1:0] ACCEPTED = 2'd0, OVER_LIMIT = 2'd1, NO_FUNDS = 2'd2, UNDEFINED = 2'd3;
    localparam int STEP = 43;                             // bits of a step
    localparam int SLOTS = 2 * LANES;                     // steps in the window, so that a stall starves no lane
    localparam int FW = $clog2(STEP * SLOTS + 1);

    if (LANES < 1 || LANES > 8) begin : g_bad_parameters
        $error("ballarch_ledger: need 1 <= LANES <= 8");
    end

    // The cells, and the window: its oldest step is in the low bits, and fill_q counts bits.
    logic [511:0] balance_q, limit_q, most_q;
    logic [STEP*SLOTS-1:0] window_q, window_d, arriving;
    logic [FW-1:0] fill_q, fill_d, added, removed;

    // One entry per lane.
    wire [LANES-1:0] room, present, commit;
    wire [32*LANES-1:0] n, saw_limit, saw_balance, put, reply;
    wire [2*LANES-1:0] status;
    // The footprint, one bit per account: pay updates balance[a] and reads limit[a], pay and give merge into
    // balance[b] and most[b], limit sets limit[a], look reads balance[a], reset sets balance[a].
    wire [16*LANES-1:0] updates, merges, limits, looks, resets;
    wire [32*LANES-1:0] sees, changes;                    // the same as {limit, balance}; no step sees most
    logic [LANES-1:0] take;
    logic [31:0] changed;
    logic running, go;

    wire [511:0] balance_d, limit_d, most_d;
    genvar k, c;

    for (k = 0; k < LANES; k = k + 1) begin : g_lane
        wire [2:0] op;
        wire [3:0] a, b;
        wire [8:0] at;
        wire [31:0] amount, limit, balance, rest;
        wire [1:0] verdict;
        assign {amount, b, a, op} = window_q[STEP*k +: STEP];
        assign present[k] = fill_q > FW'(STEP * k);
        assign room[k] = fill_q <= FW'(STEP * (SLOTS - 1 - k));

        assign updates[16*k +: 16] = op == PAY ? 16'd1 << a : 16'd0;
        assign merges[16*k +: 16] = (op == PAY || op == GIVE) ? 16'd1 << b : 16'd0;
        assign limits[16*k +: 16] = op == LIMIT ? 16'd1 << a : 16'd0;
        assign looks[16*k +: 16] = op == LOOK ? 16'd1 << a : 16'd0;
        assign resets[16*k +: 16] = op == RESET ? 16'd1 << a : 16'd0;
        assign sees[32*k +: 32] = {updates[16*k +: 16], updates[16*k +: 16] | looks[16*k +: 16]};
        assign changes[32*k +: 32] = {limits[16*k +: 16],
                                      updates[16*k +: 16] | merges[16*k +: 16] | resets[16*k +: 16]};

        assign at = {a, 5'd0};
        assign saw_limit[32*k +: 32] = limit_q[at +: 32];
        assign saw_balance[32*k +: 32] = balance_q[at +: 32];
        assign limit = saw_limit[32*k +: 32];
        assign balance = saw_balance[32*k +: 32];
        assign rest = balance - amount;
        assign verdict = op > RESET ? UNDEFINED : op != PAY ? ACCEPTED
            : amount > limit ? OVER_LIMIT : amount > balance ? NO_FUNDS : ACCEPTED;

        assign n[32*k +: 32] = amount;
        assign put[32*k +: 32] = op == RESET ? amount : rest;
        assign status[2*k +: 2] = verdict;
        assign reply[32*k +: 32] = op == LOOK ? balance : (op == PAY && verdict == ACCEPTED) ? rest : 32'd0;
        assign commit[k] = take[k] && verdict == ACCEPTED;
    end

    assign go = out_ready || !out_valid[0];               // the last answers leave, or have left
    always_comb begin : p_take
        integer i;
        running = go;
        changed = 32'd0;
        take = '0;
        for (i = 0; i < LANES; i = i + 1) begin
            running = running && present[i] && (sees[32*i +: 32] & changed) == 32'd0;
            take[i] = running;
            changed = changed | changes[32*i +: 32];
        end
    end

    function automatic logic [31:0] latest(input logic [31:0] old, input logic [LANES-1:0] write,
                                           input logic [32*LANES-1:0] value);
        integer i;
        latest = old;
        for (i = 0; i < LANES; i = i + 1)
            if (write[i]) latest = value[32*i +: 32];
    endfunction

    // A balanced tree in heap order: the lanes are its leaves, node i joins nodes 2i and 2i + 1, and node 0
    // starts as the old value.
    function automatic logic [31:0] merged(input logic sum, input logic [31:0] old,
                                           input logic [32*LANES-1:0] operand);
        integer i;
        logic [31:0] x, y;
        logic [64*LANES-1:0] node;
        node = '0;
        node[31:0] = old;
        node[32*LANES +: 32*LANES] = operand;
        for (i = LANES - 1; i >= 0; i = i - 1) begin
            x = node[64*i +: 32];
            y = node[64*i + 32 +: 32];
            node[32*i +: 32] = sum ? x + y : x > y ? x : y;
        end
        merged = node[31:0];
    endfunction

    for (c = 0; c < 16; c = c + 1) begin : g_account
        wire [LANES-1:0] set_limit, set_balance, put_balance;
        wire [32*LANES-1:0] operand, lasting;
        wire [31:0] kept;
        for (k = 0; k < LANES; k = k + 1) begin : g_write
            assign set_limit[k] = commit[k] && limits[16*k + c];
            assign set_balance[k] = commit[k] && resets[16*k + c];
            assign put_balance[k] = commit[k] && (resets[16*k + c] || updates[16*k + c]);
            assign operand[32*k +: 32] = (commit[k] && merges[16*k + c]) ? n[32*k +: 32] : 32'd0;
            assign lasting[32*k +: 32] = (set_balance >> (k + 1)) != '0 ? 32'd0 : operand[32*k +: 32];
        end
        assign kept = latest(balance_q[32*c +: 32], put_balance, put);
        assign balance_d[32*c +: 32] = merged(1'b1, kept, lasting);
        assign limit_d[32*c +: 32] = latest(limit_q[32*c +: 32], set_limit, n);
        assign most_d[32*c +: 32] = merged(1'b0, most_q[32*c +: 32], operand);
    end

    always_comb begin : p_window
        integer i;
        arriving = '0;
        added = '0;
        removed = '0;
        for (i = 0; i < LANES; i = i + 1) begin
            if (in_valid[i] && room[i]) begin
                arriving[STEP*i +: STEP] = in_step[STEP*i +: STEP];
                added = FW'(STEP * (i + 1));
            end
            if (take[i]) removed = FW'(STEP * (i + 1));
        end
        fill_d = fill_q + added - removed;
        window_d = (window_q | (arriving << fill_q)) >> removed;
    end

    // The commit.
    always_ff @(posedge clk or negedge rst_n) begin
        if (!rst_n) begin
            balance_q <= {16{32'd1000}};
            limit_q <= {16{32'd500}};
            most_q <= '0;
            window_q <= '0;
            fill_q <= '0;
            out_valid <= '0;
            out_status <= '0;
            out_reply <= '0;
        end else begin
            balance_q <= balance_d;
            limit_q <= limit_d;
            most_q <= most_d;
            window_q <= window_d;
            fill_q <= fill_d;
            if (go) begin
                out_valid <= take;
                out_status <= status;
                out_reply <= reply;
            end
        end
    end

    assign in_ready = room;
    assign cells = {most_q, limit_q, balance_q};
endmodule
