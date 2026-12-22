// Bench of ballarch_ledger. The serial program below is the reference; it is itself compared with
// conformance/ledger.out and ledger.end.
//
//   file    conformance/ledger.in, first with all lanes offered and all answers taken, then with a random number
//           of lanes offered and answers taken at random. With +trace the first run writes
//           build/ledger.trace for tools/ballarch.py judge.
//   random  random steps on 2, 4 or 16 accounts with amounts up to 2**32 - 1 and undefined operations. Every
//           other run is cut off by a reset with steps and answers open.
//   pairs   each of the 16 pairs of accesses of section 4.1 on one balance after another, and streams in which many
//           lanes meet in one cell without a wait. The number of edges must be the one that the waits alone require.
//
// At every edge of every run the cells must be those of the serial program after exactly the steps answered so
// far: a commit is whole, and no answer comes before or after it. An answer that is not taken must stay.
`timescale 1ns / 1ps
module tb_ledger;
    parameter int LANES = 4;
    localparam int MAXS = 8192;
    localparam logic [2:0] PAY = 3'd0, GIVE = 3'd1, LIMIT = 3'd2, LOOK = 3'd3, RESET = 3'd4;
    localparam logic [1535:0] INITIAL = {{16{32'd0}}, {16{32'd500}}, {16{32'd1000}}};   // most, limit, balance

    logic clk = 1'b0;
    logic rst_n = 1'b1;                            // so that the first reset is an edge too
    always #5 clk = ~clk;

    logic [LANES-1:0] in_valid = '0;
    logic [43*LANES-1:0] in_step = '0;
    logic out_ready = 1'b0;
    logic [LANES-1:0] in_ready, out_valid;
    logic [2*LANES-1:0] out_status;
    logic [32*LANES-1:0] out_reply;
    logic [1535:0] cells;
    ballarch_ledger #(.LANES(LANES)) dut (.*);

    int failures = 0;
    string label;
    task automatic fail(input string what);
        failures++;
        if (failures <= 5 || $test$plusargs("verbose")) $display("FAIL %s: %s", label, what);
    endtask

    int lcg = 12345;
    function automatic int next_rand(input int n);
        lcg = (lcg * 1103515245 + 12345) & 32'h7fffffff;
        return (lcg >> 8) % n;
    endfunction

    // ---- the serial program: runs one step on the model and returns {status, reply}
    logic [1535:0] model;
    function automatic logic [33:0] serial(input logic [42:0] s);
        int a, b;                                  // where the words of the two accounts start
        logic [31:0] n, reply;
        logic [1:0] status;
        n = s[42:11];
        b = 32 * int'(s[10:7]);
        a = 32 * int'(s[6:3]);
        status = 2'd0;
        reply = 32'd0;
        if (s[2:0] > RESET) status = 2'd3;
        else if (s[2:0] == LIMIT) model[512 + a +: 32] = n;
        else if (s[2:0] == LOOK) reply = model[a +: 32];
        else if (s[2:0] == RESET) model[a +: 32] = n;
        else begin
            if (s[2:0] == PAY) begin
                if (n > model[512 + a +: 32]) status = 2'd1;
                else if (n > model[a +: 32]) status = 2'd2;
                else begin
                    reply = model[a +: 32] - n;
                    model[a +: 32] = reply;
                end
            end
            if (status == 2'd0) begin
                model[b +: 32] = model[b +: 32] + n;
                if (n > model[1024 + b +: 32]) model[1024 + b +: 32] = n;
            end
        end
        return {status, reply};
    endfunction

    // ---- one run: the steps, how far it is, and the two sides of the block
    logic [42:0] steps[0:MAXS-1];
    logic [33:0] answers[0:MAXS-1];                // ledger.out
    int n_steps, taken, answered, commits, edges;
    bit slow, from_file, fresh;
    logic [35*LANES-1:0] held;
    integer trace = 0;

    always @(negedge clk) begin
        int offer;
        logic [LANES-1:0] v;
        logic [43*LANES-1:0] w;
        offer = slow ? next_rand(LANES + 1) : LANES;
        v = '0;
        w = '1;                                    // what an idle lane carries must not matter
        for (int k = 0; k < LANES; k++)
            if (k < offer && taken + k < n_steps) begin
                v[k] = 1'b1;
                w[43*k +: 43] = steps[taken + k];
            end
        in_valid <= v;
        in_step <= w;
        out_ready <= !slow || next_rand(3) != 0;
    end

    always @(posedge clk) begin
        logic [33:0] want, got;
        if (rst_n) begin
            edges++;
            if ((out_valid & (out_valid + 1)) != 0) fail("a gap between the answers");
            if (fresh) begin
                for (int k = 0; k < LANES; k++)
                    if (out_valid[k]) begin
                        if (answered == n_steps) fail("more answers than steps");
                        else begin
                            want = serial(steps[answered]);
                            got = {out_status[2*k +: 2], out_reply[32*k +: 32]};
                            if (got != want)
                                fail($sformatf("step %0d answers %0d %0d, but the serial program %0d %0d", answered,
                                               got[33:32], got[31:0], want[33:32], want[31:0]));
                            if (from_file && want != answers[answered]) fail("the bench differs from ledger.out");
                            answered++;
                        end
                    end
            end else if ({out_valid, out_status, out_reply} != held) fail("an answer changed before it was taken");
            if (cells != model) fail($sformatf("after %0d answers the cells differ from the serial program", answered));
            if (dut.take != 0) begin
                commits++;
                if (trace != 0) write_commit();
            end
            for (int k = 0; k < LANES; k++) if (in_valid[k] && in_ready[k]) taken++;
            fresh = !out_valid[0] || out_ready;
            held = {out_valid, out_status, out_reply};
        end
    end

    // ---- the trace of conformance/README.md: what each lane saw and did, read from the block itself
    task automatic write_commit();
        logic [31:0] n;
        logic [3:0] a, b;
        logic [2:0] op;
        for (int k = 0; k < LANES; k++)
            if (dut.take[k]) begin
                {n, b, a, op} = dut.window_q[43*k +: 43];
                case (op)
                    PAY: begin
                        $fwrite(trace, "{\"step\":\"bank.pay\",\"do\":[[\"see\",\"bank.limit[%0d]\",%0d],", a,
                                dut.saw_limit[32*k +: 32]);
                        $fwrite(trace, "[\"see\",\"bank.balance[%0d]\",%0d]", a, dut.saw_balance[32*k +: 32]);
                        if (dut.commit[k])
                            $fwrite(trace, ",[\"set\",\"bank.balance[%0d]\",%0d],", a, dut.put[32*k +: 32]);
                    end
                    GIVE: $fwrite(trace, "{\"step\":\"bank.give\",\"do\":[");
                    LIMIT: $fwrite(trace, "{\"step\":\"bank.limit\",\"do\":[[\"set\",\"bank.limit[%0d]\",%0d]", a, n);
                    LOOK: $fwrite(trace, "{\"step\":\"bank.look\",\"do\":[[\"see\",\"bank.balance[%0d]\",%0d]",
                                  a, dut.saw_balance[32*k +: 32]);
                    default: $fwrite(trace, "{\"step\":\"bank.reset\",\"do\":[[\"set\",\"bank.balance[%0d]\",%0d]",
                                     a, dut.put[32*k +: 32]);
                endcase
                if ((op == PAY || op == GIVE) && dut.commit[k])
                    $fwrite(trace, "[\"+\",\"bank.balance[%0d]\",%0d],[\"max\",\"bank.most[%0d]\",%0d]", b, n, b, n);
                if (dut.commit[k]) $fwrite(trace, "],\"reply\":%0d}\n", dut.reply[32*k +: 32]);
                else if (dut.status[2*k +: 2] == 2'd1) $fwrite(trace, "],\"refused\":\"limit\"}\n");
                else $fwrite(trace, "],\"refused\":\"funds\"}\n");
            end
        $fwrite(trace, "{\"commit\":%0d}\n", commits);
    endtask

    task automatic write_cells();                  // those that differ from the default
        string comma, kind;
        logic [31:0] usual;
        comma = "";
        $fwrite(trace, "{\"cells\":{");
        for (int i = 0; i < 48; i++) begin
            kind = "balance";
            usual = 32'd1000;
            if (i >= 16) begin
                kind = "limit";
                usual = 32'd500;
            end
            if (i >= 32) begin
                kind = "most";
                usual = 32'd0;
            end
            if (cells[32*i +: 32] != usual) begin
                $fwrite(trace, "%s\"bank.%s[%0d]\":%0d", comma, kind, i % 16, cells[32*i +: 32]);
                comma = ",";
            end
        end
        $fwrite(trace, "}}\n");
    endtask

    task automatic start(input string name, input bit slowly);
        label = name;
        #2 rst_n = 1'b0;                           // between two edges
        #1 if (out_valid != '0 || cells != INITIAL) fail("reset left something behind");
        slow = slowly;
        taken = 0;
        answered = 0;
        commits = 0;
        edges = 0;
        fresh = 1'b1;
        model = INITIAL;
        repeat (2) @(posedge clk);
        @(negedge clk) rst_n = 1'b1;
    endtask

    // Until every step is answered, then two edges more; or for at most `limit` edges, if that is not 0.
    task automatic finish(input int limit);
        while (answered < n_steps && edges < 20 * n_steps + 100 && (limit == 0 || edges < limit)) @(posedge clk);
        if (limit == 0 && answered < n_steps) fail($sformatf("stuck after %0d of %0d answers", answered, n_steps));
        if (answered == n_steps) repeat (2) @(posedge clk);
        #1;
    endtask

    integer fi, fo, fe, op, a, b, n, status, reply;
    logic [1535:0] final_cells;
    task automatic load_file();
        fi = $fopen("../../conformance/ledger.in", "r");
        fo = $fopen("../../conformance/ledger.out", "r");
        fe = $fopen("../../conformance/ledger.end", "r");
        if (fi == 0 || fo == 0 || fe == 0) $fatal(1, "tb_ledger: run it in reference/rtl");
        n_steps = 0;
        while ($fscanf(fi, "%d %d %d %d", op, a, b, n) == 4) begin
            if ($fscanf(fo, "%d %d", status, reply) != 2) $fatal(1, "tb_ledger: ledger.out is too short");
            steps[n_steps] = {n[31:0], b[3:0], a[3:0], op[2:0]};
            answers[n_steps] = {status[1:0], reply[31:0]};
            n_steps++;
        end
        for (int i = 0; i < 48; i++) begin
            if ($fscanf(fe, "%d", n) != 1) $fatal(1, "tb_ledger: ledger.end is too short");
            final_cells[32*i +: 32] = n[31:0];
        end
    endtask

    task automatic load_random(input int count, input int accounts);
        logic [31:0] amount;
        logic [2:0] kind;
        n_steps = count;
        for (int i = 0; i < count; i++) begin
            case (next_rand(14))
                0, 1: kind = GIVE;
                2, 3: kind = LIMIT;
                4, 5: kind = LOOK;
                6, 7: kind = RESET;
                8: kind = 3'(5 + next_rand(3));
                default: kind = PAY;
            endcase
            case (next_rand(8))
                0: amount = 32'd0;
                1: amount = 32'hffffffff - 32'(next_rand(3));
                2: amount = {16'(next_rand(65536)), 16'(next_rand(65536))};
                3, 4: amount = 32'(next_rand(2000));
                default: amount = 32'(next_rand(100));
            endcase
            steps[i] = {amount, 4'(next_rand(accounts)), 4'(next_rand(accounts)), kind};
        end
    endtask

    function automatic logic [42:0] touch(input int access, input logic [3:0] account, input int n);
        case (access)
            0: return {32'd0, 4'd0, account, LOOK};                                            // read
            1: return {32'(n), 4'd0, account, RESET};                                          // set
            2: return {32'(n), account, 4'd0, GIVE};                                           // merge
            default: return {32'd1, 4'd15, account, PAY};                                      // update
        endcase
    endfunction

    // Stream 4 * x + y: access x, then access y, on account 0, then on account 1, and so on. The others have no waits.
    localparam int STREAMS = 21;
    task automatic load_stream(input int stream);
        n_steps = 64 * LANES;
        for (int i = 0; i < n_steps; i++)
            case (stream)
                16: steps[i] = touch(i % 2 + 1, 4'd3, i);                                      // set, merge, set, ...
                17: steps[i] = {32'(i), 4'd0, 4'd3, LIMIT};                                    // set, one limit
                18: steps[i] = {32'd1, 4'd15, 4'(i % 8), PAY};                                 // merge, one payee
                19: steps[i] = {32'(i + 9), 4'd15, 4'(i / 2 % 8), i % 2 == 0 ? PAY : LIMIT};   // read, set, one limit
                20: steps[i] = {32'(i), 4'd0, 4'(i / 2 % 8), i % 2 == 0 ? LIMIT : LOOK};       // no common cell
                default: steps[i] = touch(i % 2 == 0 ? stream / 4 : stream % 4, 4'(i / 2 % 8), i);
            endcase
    endtask

    // One edge for LANES steps. If the second step of each pair waits for the first, one edge for the first step alone,
    // then one for every second step together with the first of the next pair.
    function automatic int edges_needed(input int stream);
        if (stream < 16 && stream / 4 != 0 && (stream % 4 == 0 || stream % 4 == 3) && LANES > 1) return n_steps / 2 + 1;
        return n_steps / LANES;
    endfunction

    int runs = 0;
    initial begin
        load_file();
        from_file = 1'b1;
        for (int speed = 0; speed < 2; speed++) begin
            start("file", speed != 0);
            if (speed == 0 && $test$plusargs("trace")) begin
                trace = $fopen("build/ledger.trace", "w");
                $fwrite(trace, "{\"start\":{\"defaults\":{\"bank.balance\":1000,\"bank.limit\":500,\"bank.most\":0},");
                $fwrite(trace, "\"cells\":{},\"calls\":[]}}\n");
            end
            finish(0);
            if (cells != final_cells) fail("the final cells differ from ledger.end");
            if (speed == 0) $display("%0d lanes: %0d steps in %0d edges", LANES, answered, commits);
            if (trace != 0) begin
                write_cells();
                $fclose(trace);
            end
            trace = 0;
        end
        from_file = 1'b0;
        for (runs = 0; runs < 200; runs++) begin
            load_random(200, runs % 3 == 0 ? 2 : runs % 3 == 1 ? 4 : 16);
            start($sformatf("random %0d", runs), runs % 4 < 2);
            finish(runs % 2 == 0 ? 0 : 1 + next_rand(60));
        end
        for (int stream = 0; stream < STREAMS; stream++) begin
            load_stream(stream);
            start($sformatf("stream %0d", stream), 1'b0);
            finish(0);
            if (commits != edges_needed(stream))
                fail($sformatf("%0d edges for %0d steps, but the waits need %0d", commits, n_steps, edges_needed(stream)));
        end
        if (failures == 0) $display("RESULT: PASS (LANES=%0d)", LANES);
        else $display("RESULT: FAIL (%0d failed checks)", failures);
        $finish;
    end
endmodule
