`timescale 1ns/1ps

// Exercise the generated SBuffer with the same TSMC28 1RW models as Difftest.
// All stimulus is driven after an edge; the monitor samples accepted requests.
module SBufferReplayTest;
  logic clock = 0;
  always #5 clock = ~clock;

  logic reset = 1;
  logic io_enq_ready, io_enq_valid = 0;
  logic [39:0] io_enq_bits_vaddr = 0;
  logic [31:0] io_enq_bits_paddr = 0;
  logic [63:0] io_enq_bits_data = 0;
  logic [7:0] io_enq_bits_mask = 8'hff;
  logic io_dcache_ready = 1, io_dcache_valid;
  logic [39:0] io_dcache_bits_vaddr;
  logic [31:0] io_dcache_bits_paddr;
  logic [511:0] io_dcache_bits_data;
  logic [63:0] io_dcache_bits_mask;
  logic [1:0] io_dcache_bits_id;
  logic io_dcache_resp_valid = 0;
  logic [1:0] io_dcache_resp_bits_id = 0;
  logic io_dcache_resp_bits_hit = 0;
  logic io_dcache_resp_bits_refill_success = 0;
  logic io_dcache_resp_bits_replay = 0;
  logic io_forward_0_req_ready, io_forward_0_req_valid = 0;
  logic io_forward_0_lookup_start = 0;
  logic [39:0] io_forward_0_req_bits_vaddr = 0;
  logic [31:0] io_forward_0_req_bits_paddr = 0;
  logic [1:0] io_forward_0_req_bits_size = 3;
  logic io_forward_0_resp_valid, io_forward_0_resp_bits_hit;
  logic [63:0] io_forward_0_resp_bits_data;
  logic [7:0] io_forward_0_resp_bits_mask;
  logic io_flush = 0, io_empty, io_debug_snapshot = 0;

  SBuffer dut (.*);

  typedef struct packed {
    logic [1:0] id;
    logic [31:0] addr;
    logic [511:0] data;
    logic [63:0] mask;
  } request_t;
  request_t requests[$];
  request_t held;
  bit stalled = 0;
  int cycle = 0;
  int passed = 0;
  logic [1:0] idA, idB, replayId;
  logic [1:0] rrIds[4];

  // A response belongs to the transfer at this edge, even when the caller
  // has already presented the next address and is waiting for its lookup.
  always @(posedge clock) begin : check_forward_latency
    bit accepted;
    bit in_reset;
    accepted = io_forward_0_req_valid && io_forward_0_req_ready;
    in_reset = reset;
    #1;
    if (!in_reset && io_forward_0_resp_valid !== accepted)
      $fatal(1, "forward response valid does not match accepted request");
  end

  always @(posedge clock) begin
    cycle++;
    if (reset) begin
      requests.delete();
      stalled = 0;
    end else begin
      if (stalled) begin
        if (io_dcache_valid !== 1'b1 ||
            io_dcache_bits_id !== held.id ||
            io_dcache_bits_paddr !== held.addr ||
            io_dcache_bits_mask !== held.mask)
          $fatal(1, "cycle %0d: stalled request changed", cycle);
        for (int b = 0; b < 64; b++)
          if (held.mask[b] && io_dcache_bits_data[b*8 +: 8] !== held.data[b*8 +: 8])
            $fatal(1, "cycle %0d: stalled data byte %0d changed", cycle, b);
      end
      held = '{io_dcache_bits_id, io_dcache_bits_paddr,
               io_dcache_bits_data, io_dcache_bits_mask};
      stalled = io_dcache_valid && !io_dcache_ready;
      if (io_dcache_valid && io_dcache_ready)
        requests.push_back(held);
    end
  end

  task automatic tick;
    @(posedge clock);
    #1;
  endtask

  task automatic restart;
    reset = 1;
    io_enq_valid = 0;
    io_dcache_resp_valid = 0;
    io_forward_0_req_valid = 0;
    io_forward_0_lookup_start = 0;
    io_dcache_ready = 1;
    io_enq_bits_mask = 8'hff;
    io_forward_0_req_bits_size = 3;
    io_flush = 0;
    repeat (3) tick();
    reset = 0;
    // Drain permits prompt writeout without depending on replacement ages.
    io_flush = 1;
    tick();
  endtask

  task automatic enqueue(input logic [31:0] addr, input logic [63:0] data);
    io_enq_bits_paddr = addr;
    io_enq_bits_vaddr = {8'b0, addr};
    io_enq_bits_data = data;
    io_enq_valid = 1;
    #1;
    if (io_enq_ready !== 1'b1)
      $fatal(1, "cycle %0d: enqueue unexpectedly blocked at %h", cycle, addr);
    tick();
    io_enq_valid = 0;
  endtask

  task automatic enqueue_alias(input logic [39:0] vaddr,
                               input logic [31:0] paddr,
                               input logic [63:0] data);
    io_enq_bits_paddr = paddr;
    io_enq_bits_vaddr = vaddr;
    io_enq_bits_data = data;
    io_enq_valid = 1;
    #1;
    if (io_enq_ready !== 1'b1)
      $fatal(1, "cycle %0d: aliased enqueue unexpectedly blocked at %h", cycle, paddr);
    tick();
    io_enq_valid = 0;
  endtask

  task automatic receive(input logic [31:0] addr, input logic [63:0] data,
                         input int byte_offset, output logic [1:0] id);
    receive_masked(addr, data, 8'hff, byte_offset, id);
  endtask

  task automatic receive_masked(input logic [31:0] addr,
                                input logic [63:0] data,
                                input logic [7:0] byteMask,
                                input int byte_offset,
                                output logic [1:0] id);
    request_t req;
    int budget;
    budget = 64;
    while (requests.size() == 0 && budget > 0) begin
      tick();
      budget--;
    end
    if (requests.size() == 0)
      $fatal(1, "cycle %0d: timed out waiting for request %h", cycle, addr);
    req = requests.pop_front();
    if (req.addr !== addr || req.mask !== ({56'b0, byteMask} << byte_offset))
      $fatal(1, "cycle %0d: request mismatch: addr=%h mask=%h", cycle, req.addr, req.mask);
    for (int b = 0; b < 8; b++)
      if (byteMask[b] && req.data[(byte_offset+b)*8 +: 8] !== data[b*8 +: 8])
        $fatal(1, "cycle %0d: request byte %0d mismatch", cycle, byte_offset+b);
    id = req.id;
  endtask

  task automatic respond(input logic [1:0] id, input bit replay);
    io_dcache_resp_valid = 1;
    io_dcache_resp_bits_id = id;
    io_dcache_resp_bits_replay = replay;
    io_dcache_resp_bits_hit = !replay;
    tick();
    io_dcache_resp_valid = 0;
    io_dcache_resp_bits_replay = 0;
    io_dcache_resp_bits_hit = 0;
  endtask

  task automatic quiet(input int cycles);
    for (int i = 0; i < cycles; i++) begin
      tick();
      if (requests.size() != 0)
        $fatal(1, "cycle %0d: unexpected or duplicate request", cycle);
    end
  endtask

  task automatic complete_case(input string name);
    quiet(3);
    if (io_empty !== 1'b1)
      $fatal(1, "cycle %0d: buffer did not empty in %s", cycle, name);
    passed++;
    $display("PASS %s", name);
  endtask

  task automatic forward(input logic [31:0] addr, input logic [63:0] data);
    forward_at({8'b0, addr}, addr, 1'b1, data);
  endtask

  task automatic forward_at(input logic [39:0] vaddr,
                            input logic [31:0] paddr,
                            input bit expected_hit,
                            input logic [63:0] expected_data);
    forward_masked(vaddr, paddr, 2'd3, expected_hit ? 8'hff : 8'h00, expected_data);
  endtask

  task automatic forward_masked(input logic [39:0] vaddr,
                                input logic [31:0] paddr,
                                input logic [1:0] size,
                                input logic [7:0] expected_mask,
                                input logic [63:0] expected_data);
    int budget;
    io_forward_0_req_bits_paddr = paddr;
    io_forward_0_req_bits_vaddr = vaddr;
    io_forward_0_req_bits_size = size;
    io_forward_0_lookup_start = 1;
    tick();
    io_forward_0_lookup_start = 0;
    io_forward_0_req_valid = 1;
    #1;
    budget = 16;
    while (io_forward_0_req_ready !== 1'b1 && budget > 0) begin
      tick();
      budget--;
    end
    if (io_forward_0_req_ready !== 1'b1)
      $fatal(1, "forward request remained blocked after SRAM writes drained");
    tick();
    io_forward_0_req_valid = 0;
    if (io_forward_0_resp_valid !== 1'b1 ||
        io_forward_0_resp_bits_hit !== (|expected_mask))
      $fatal(1, "cycle %0d: forwarding hit mismatch at paddr=%h vaddr=%h",
             cycle, paddr, vaddr);
    if (io_forward_0_resp_bits_mask !== expected_mask ||
        io_forward_0_resp_bits_data !== expected_data)
      $fatal(1, "cycle %0d: forward mismatch paddr=%h size=%0d mask=%h/%h data=%h/%h",
             cycle, paddr, size, io_forward_0_resp_bits_mask, expected_mask,
             io_forward_0_resp_bits_data, expected_data);
  endtask

  initial begin
    // A timeout is retried once, with the same ID/data, after the backoff.
    restart();
    enqueue(32'h1000, 64'h0123456789abcdef);
    receive(32'h1000, 64'h0123456789abcdef, 0, idA);
    respond(idA, 1);
    quiet(16);
    receive(32'h1000, 64'h0123456789abcdef, 0, replayId);
    if (replayId !== idA) $fatal(1, "replay changed entry ID");
    quiet(24);
    respond(idA, 0);
    complete_case("backoff and exactly one resend");

    // A completion arriving with a registered preselection cancels the retry.
    restart();
    enqueue(32'h1000, 64'h1111222233334444);
    receive(32'h1000, 64'h1111222233334444, 0, idA);
    respond(idA, 1);
    quiet(16);
    respond(idA, 0);
    quiet(24);
    // Reuse the released slot: no stale retry may read its replacement data.
    enqueue(32'h2000, 64'h5555666677778888);
    receive(32'h2000, 64'h5555666677778888, 0, idB);
    respond(idB, 0);
    complete_case("completion invalidates preselection before slot reuse");

    // Another replay response restarts backoff, including stale preselection.
    restart();
    enqueue(32'h1000, 64'hfedcba9876543210);
    receive(32'h1000, 64'hfedcba9876543210, 0, idA);
    respond(idA, 1);
    quiet(16);
    respond(idA, 1);
    quiet(16);
    receive(32'h1000, 64'hfedcba9876543210, 0, replayId);
    quiet(24);
    respond(idA, 0);
    complete_case("new replay response restarts backoff");

    // A write owns the 1RW SRAM port exactly when the retry is ready.
    restart();
    enqueue(32'h1000, 64'h1020304050607080);
    receive(32'h1000, 64'h1020304050607080, 0, idA);
    respond(idA, 1);
    quiet(16);
    io_dcache_ready = 0;
    enqueue(32'h2000, 64'h8877665544332211);
    repeat (4) tick();
    if (io_dcache_valid !== 1'b1 || io_dcache_bits_id !== idA)
      $fatal(1, "retry was lost during SRAM write stall");
    // Further writes to the other entry must not disturb parked read data.
    enqueue(32'h2000, 64'h9988776655443322);
    repeat (4) tick();
    io_dcache_ready = 1;
    receive(32'h1000, 64'h1020304050607080, 0, replayId);
    respond(idA, 0);
    receive(32'h2000, 64'h9988776655443322, 0, idB);
    respond(idB, 0);
    complete_case("SRAM write priority and DCache backpressure");

    // A younger same-block store can forward but cannot pass its replaying elder.
    restart();
    enqueue(32'h1000, 64'h0102030405060708);
    receive(32'h1000, 64'h0102030405060708, 0, idA);
    respond(idA, 1);
    io_dcache_ready = 0;
    enqueue(32'h1008, 64'ha1a2a3a4a5a6a7a8);
    forward(32'h1000, 64'h0102030405060708);
    forward(32'h1008, 64'ha1a2a3a4a5a6a7a8);
    repeat (20) tick();
    io_dcache_ready = 1;
    receive(32'h1000, 64'h0102030405060708, 0, replayId);
    quiet(12);
    respond(idA, 0);
    receive(32'h1000, 64'ha1a2a3a4a5a6a7a8, 8, idB);
    if (idB === idA) $fatal(1, "younger store merged into inflight elder");
    respond(idB, 0);
    complete_case("same-block ordering and active/inflight forwarding");

    // Both timeout candidates survive arbitration and each launches once.
    restart();
    enqueue(32'h1000, 64'h1010101010101010);
    receive(32'h1000, 64'h1010101010101010, 0, idA);
    respond(idA, 1);
    enqueue(32'h2000, 64'h2020202020202020);
    receive(32'h2000, 64'h2020202020202020, 0, idB);
    respond(idB, 1);
    io_dcache_ready = 0;
    repeat (24) tick();
    io_dcache_ready = 1;
    receive(32'h1000, 64'h1010101010101010, 0, replayId);
    if (replayId !== idA) $fatal(1, "first replay ID mismatch");
    receive(32'h2000, 64'h2020202020202020, 0, replayId);
    if (replayId !== idB) $fatal(1, "second replay ID mismatch");
    quiet(24);
    respond(idA, 0);
    respond(idB, 0);
    complete_case("multiple expired replay candidates");

    // Reset discards a timeout that is already ready to be selected.
    restart();
    enqueue(32'h1000, 64'h1234);
    receive(32'h1000, 64'h1234, 0, idA);
    respond(idA, 1);
    quiet(16);
    restart();
    quiet(24);
    complete_case("reset discards pending replay");

    // Consecutive merges must drain in order before forwarding can read.
    restart();
    io_dcache_ready = 0;
    enqueue(32'h3000, 64'h0102030405060708);
    enqueue(32'h3000, 64'h1112131415161718);
    io_enq_bits_mask = 8'h0f;
    enqueue(32'h3000, 64'hffffffffdeadbeef);
    io_enq_bits_mask = 8'hff;
    forward(32'h3000, 64'h11121314deadbeef);
    io_dcache_ready = 1;
    receive(32'h3000, 64'h11121314deadbeef, 0, idA);
    respond(idA, 0);
    complete_case("consecutive masked writes and immediate forwarding");

    // A queued physical write must not create a request after reset.
    restart();
    enqueue(32'h4000, 64'hbad0bad0bad0bad0);
    restart();
    quiet(8);
    enqueue(32'h4000, 64'h123456789abcdef0);
    forward(32'h4000, 64'h123456789abcdef0);
    receive(32'h4000, 64'h123456789abcdef0, 0, idA);
    respond(idA, 0);
    complete_case("reset invalidates queued write metadata before slot reuse");

    // Same virtual line may name distinct physical lines after translation;
    // the read row must use both tags, and a physical miss must remain a miss.
    restart();
    io_dcache_ready = 0;
    enqueue_alias(40'h1000, 32'h5000, 64'h1111222233334444);
    enqueue_alias(40'h1000, 32'h6000, 64'haaaabbbbccccdddd);
    forward_at(40'h1000, 32'h6000, 1'b1, 64'haaaabbbbccccdddd);
    forward_at(40'h2000, 32'h6000, 1'b0, 64'b0);
    forward_at(40'h1000, 32'h6000, 1'b1, 64'haaaabbbbccccdddd);
    forward_at(40'h1000, 32'h7000, 1'b0, 64'b0);
    io_dcache_ready = 1;
    receive(32'h5000, 64'h1111222233334444, 0, idA);
    respond(idA, 0);
    receive(32'h6000, 64'haaaabbbbccccdddd, 0, idB);
    respond(idB, 0);
    complete_case("forward selects physical line under virtual alias");

    // Completion clears the old mask one cycle later. Immediate reuse must
    // initialize the whole mask instead of retaining bytes from the old row.
    restart();
    enqueue(32'h8000, 64'h1111222233334444);
    receive(32'h8000, 64'h1111222233334444, 0, idA);
    respond(idA, 0);
    io_dcache_ready = 0;
    enqueue(32'h9008, 64'h5555666677778888);
    forward_at(40'h9000, 32'h9000, 1'b0, 64'b0);
    forward(32'h9008, 64'h5555666677778888);
    io_dcache_ready = 1;
    receive(32'h9000, 64'h5555666677778888, 8, idB);
    if (idA !== idB) $fatal(1, "expected immediate reuse of completed slot");
    respond(idB, 0);
    complete_case("completion clear and immediate slot reuse preserve mask");

    // An accepted forward sees the pre-edge line even if that same edge
    // completes its DCache write. Later requests must see no stale mask.
    restart();
    enqueue(32'ha000, 64'h0123456789abcdef);
    receive(32'ha000, 64'h0123456789abcdef, 0, idA);
    io_forward_0_req_bits_paddr = 32'ha000;
    io_forward_0_req_bits_vaddr = 40'ha000;
    io_forward_0_lookup_start = 1;
    tick();
    io_forward_0_lookup_start = 0;
    // Let the CAM preselection become ready before pairing the accepted
    // request with completion on the same edge.
    begin
      int budget = 16;
      #1;
      while (io_forward_0_req_ready !== 1'b1 && budget > 0) begin
        tick();
        budget--;
      end
      if (io_forward_0_req_ready !== 1'b1)
        $fatal(1, "forward lookup did not become ready without valid");
    end
    io_forward_0_req_valid = 1;
    io_dcache_resp_valid = 1;
    io_dcache_resp_bits_id = idA;
    io_dcache_resp_bits_hit = 1;
    #1;
    if (io_forward_0_req_ready !== 1'b1)
      $fatal(1, "forward unexpectedly blocked on completion");
    tick();
    io_forward_0_req_valid = 0;
    io_dcache_resp_valid = 0;
    io_dcache_resp_bits_hit = 0;
    if (io_forward_0_resp_valid !== 1'b1 ||
        io_forward_0_resp_bits_hit !== 1'b1 ||
        io_forward_0_resp_bits_mask !== 8'hff ||
        io_forward_0_resp_bits_data !== 64'h0123456789abcdef)
      $fatal(1, "completion destroyed the accepted forward snapshot");
    forward_at(40'ha000, 32'ha000, 1'b0, 64'b0);
    complete_case("accepted forwarding snapshot survives same-cycle completion");

    // Exercise ordinary full-buffer replacement without forced drain. Every
    // entry must launch exactly once before completions free any slots.
    restart();
    io_flush = 0;
    quiet(3);
    io_dcache_ready = 0;
    for (int i = 0; i < 4; i++)
      enqueue(32'hb000 + i * 32'h1000, 64'h100 + i);
    io_dcache_ready = 1;
    for (int i = 0; i < 4; i++) begin
      receive(32'hb000 + i * 32'h1000, 64'h100 + i, 0, rrIds[i]);
      for (int j = 0; j < i; j++)
        if (rrIds[i] === rrIds[j]) $fatal(1, "round-robin eviction repeated an entry");
    end
    quiet(8);
    for (int i = 0; i < 4; i++) respond(rrIds[i], 0);
    complete_case("ordinary round-robin eviction serves all candidates once");

    // Clip each access width before F1, including the last byte of a line.
    restart();
    enqueue(32'hc038, 64'h0123456789abcdef);
    receive(32'hc000, 64'h0123456789abcdef, 56, idA);
    forward_masked(40'hc03f, 32'hc03f, 0, 8'h01, 64'h01);
    forward_masked(40'hc03e, 32'hc03e, 1, 8'h03, 64'h0123);
    forward_masked(40'hc03c, 32'hc03c, 2, 8'h0f, 64'h01234567);
    forward_masked(40'hc038, 32'hc038, 3, 8'hff, 64'h0123456789abcdef);
    respond(idA, 0);
    complete_case("all load widths at the cache-line boundary");

    // A sparse younger line overrides only its covered bytes; all remaining
    // bytes still come from the older inflight line, at every access width.
    restart();
    enqueue(32'hc038, 64'h0123456789abcdef);
    receive(32'hc000, 64'h0123456789abcdef, 56, idA);
    respond(idA, 1);
    io_dcache_ready = 0;
    io_enq_bits_mask = 8'h55;
    enqueue(32'hc038, 64'h8877665544332211);
    io_enq_bits_mask = 8'hff;
    forward_masked(40'hc038, 32'hc038, 3, 8'hff, 64'h017745558933cd11);
    forward_masked(40'hc03c, 32'hc03c, 2, 8'h0f, 64'h01774555);
    forward_masked(40'hc03e, 32'hc03e, 1, 8'h03, 64'h0177);
    forward_masked(40'hc03f, 32'hc03f, 0, 8'h01, 64'h01);
    io_dcache_ready = 1;
    receive(32'hc000, 64'h0123456789abcdef, 56, replayId);
    respond(idA, 0);
    receive_masked(32'hc000, 64'h8877665544332211, 8'h55, 56, idB);
    respond(idB, 0);
    complete_case("sparse active bytes override inflight bytes for every width");

    // A matching line is not a hit when none of the requested bytes exist.
    restart();
    io_enq_bits_mask = 8'h25;
    enqueue(32'hd000, 64'h8877665544332211);
    io_enq_bits_mask = 8'hff;
    receive_masked(32'hd000, 64'h8877665544332211, 8'h25, 0, idA);
    forward_masked(40'hd000, 32'hd000, 3, 8'h25, 64'h0000660000330011);
    forward_masked(40'hd001, 32'hd001, 0, 8'h00, 64'h0);
    forward_masked(40'hd002, 32'hd002, 1, 8'h01, 64'h33);
    forward_masked(40'hd004, 32'hd004, 2, 8'h02, 64'h6600);
    forward_masked(40'hd03f, 32'hd03f, 0, 8'h00, 64'h0);
    respond(idA, 0);
    complete_case("sparse forwarding masks and byte-range misses");

    // Invalid payload may point at an inflight elder for arbitrarily long.
    // An unrelated allocation must use its current address, not this warmup.
    restart();
    enqueue(32'he000, 64'h1111222233334444);
    receive(32'he000, 64'h1111222233334444, 0, idA);
    io_enq_bits_paddr = 32'he008;
    io_enq_bits_vaddr = 40'he008;
    quiet(4);
    enqueue(32'hf000, 64'h5555666677778888);
    io_enq_bits_paddr = 32'he008;
    io_enq_bits_vaddr = 40'he008;
    receive(32'hf000, 64'h5555666677778888, 0, idB);
    forward(32'hf000, 64'h5555666677778888);
    quiet(4);
    respond(idA, 0);
    respond(idB, 0);
    complete_case("invalid enqueue payload cannot create or alter dependencies");

    // Allocation and an older same-block successful completion share an
    // edge. The new row must not wait for a completion that already occurred.
    restart();
    enqueue(32'he000, 64'h1122334455667788);
    receive(32'he000, 64'h1122334455667788, 0, idA);
    io_dcache_resp_valid = 1;
    io_dcache_resp_bits_id = idA;
    io_dcache_resp_bits_hit = 1;
    enqueue(32'he008, 64'h99aabbccddeeff00);
    io_dcache_resp_valid = 0;
    io_dcache_resp_bits_hit = 0;
    forward(32'he008, 64'h99aabbccddeeff00);
    receive(32'he000, 64'h99aabbccddeeff00, 8, idB);
    if (idB === idA) $fatal(1, "allocation reused a not-yet-completed row");
    respond(idB, 0);
    complete_case("same-edge completion and allocation capture current dependencies");

    $display("PASS SBufferReplayTest: %0d cases", passed);
    $finish;
  end

  initial begin
    #100000;
    $fatal(1, "SBufferReplayTest watchdog timeout");
  end
endmodule
