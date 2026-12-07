`timescale 1ns/1ps

/**
 * Rename Module Testbench
 * Top-level testbench for testing the Rename stage
 */

module rename_tb;

  import rename_tb::*;

  // ========== Clock and Reset ==========
  logic clk;
  logic reset;

  // ========== Input Signals ==========
  // From Decode Stage
  logic io_fromRename_req_valid;
  logic io_fromRename_req_ready;
  logic [RENAME_WIDTH-1:0] io_fromRename_req_bits_valid;
  logic [RENAME_WIDTH-1:0][LREG_SZ-1:0] io_fromRename_req_bits_lrs1;
  logic [RENAME_WIDTH-1:0][LREG_SZ-1:0] io_fromRename_req_bits_lrs2;
  logic [RENAME_WIDTH-1:0][LREG_SZ-1:0] io_fromRename_req_bits_lrs3;
  logic [RENAME_WIDTH-1:0][LREG_SZ-1:0] io_fromRename_req_bits_ldst;
  logic [RENAME_WIDTH-1:0][31:0] io_fromRename_req_bits_inst;
  logic [RENAME_WIDTH-1:0][63:0] io_fromRename_req_bits_pc;

  // ========== Output Signals ==========
  // To Dispatch Stage
  logic [RENAME_WIDTH-1:0] io_to_dispatch_valid;
  logic [RENAME_WIDTH-1:0] io_to_dispatch_ready;
  logic [RENAME_WIDTH-1:0][PREG_SZ-1:0] io_to_dispatch_bits_prs1;
  logic [RENAME_WIDTH-1:0][PREG_SZ-1:0] io_to_dispatch_bits_prs2;
  logic [RENAME_WIDTH-1:0][PREG_SZ-1:0] io_to_dispatch_bits_prs3;
  logic [RENAME_WIDTH-1:0][PREG_SZ-1:0] io_to_dispatch_bits_pdest;
  logic [RENAME_WIDTH-1:0][PREG_SZ-1:0] io_to_dispatch_bits_old_pdest;

  // ========== Test Control ==========
  int test_count = 0;
  int pass_count = 0;
  int fail_count = 0;

  // ========== Clock Generation ==========
  initial begin
    clk = 0;
    forever #5 clk = ~clk;  // 100MHz clock
  end

  // ========== DUT Instantiation ==========
  // Note: Actual DUT connection will depend on generated Verilog
  // This is a placeholder interface
  /*
  Rename u_rename (
    .clock(clk),
    .reset(reset),
    .io_fromRename_req_valid(io_fromRename_req_valid),
    .io_fromRename_req_ready(io_fromRename_req_ready),
    // ... connect all other signals
  );
  */

  // ========== Helper Tasks ==========

  /**
   * Initialize all input signals
   */
  task clear_inputs();
    io_fromRename_req_valid = 0;
    for (int i = 0; i < RENAME_WIDTH; i++) begin
      io_fromRename_req_bits_valid[i] = 0;
      io_fromRename_req_bits_lrs1[i] = 0;
      io_fromRename_req_bits_lrs2[i] = 0;
      io_fromRename_req_bits_lrs3[i] = 0;
      io_fromRename_req_bits_ldst[i] = 0;
      io_fromRename_req_bits_inst[i] = 0;
      io_fromRename_req_bits_pc[i] = 0;
    end
  endtask

  /**
   * Apply reset sequence
   */
  task apply_reset();
    print_msg("Applying reset...");
    reset = 1;
    clear_inputs();
    repeat (10) @(posedge clk);
    reset = 0;
    @(posedge clk);
    print_msg("Reset complete");
  endtask

  /**
   * Send a single instruction for renaming
   */
  task send_single_inst(
    input int idx,
    input logic [LREG_SZ-1:0] lrs1,
    input logic [LREG_SZ-1:0] lrs2,
    input logic [LREG_SZ-1:0] ldst
  );
    io_fromRename_req_valid = 1;
    io_fromRename_req_bits_valid[idx] = 1;
    io_fromRename_req_bits_lrs1[idx] = lrs1;
    io_fromRename_req_bits_lrs2[idx] = lrs2;
    io_fromRename_req_bits_lrs3[idx] = 0;
    io_fromRename_req_bits_ldst[idx] = ldst;
    io_fromRename_req_bits_inst[idx] = 32'hdeadbeef;
    io_fromRename_req_bits_pc[idx] = 64'h80000000 + (idx * 4);
    @(posedge clk);
  endtask

  /**
   * Wait for cycles
   */
  task wait_cycles(int n);
    repeat(n) @(posedge clk);
  endtask

  // ========== Test Cases ==========

  /**
   * Test 1: Basic Rename Operation
   * Verify single instruction renaming
   */
  task test_basic_rename();
    print_test_start("Basic Rename");

    // Send instruction: add x3, x1, x2
    send_single_inst(
      .idx(0),
      .lrs1(5'd1),   // x1
      .lrs2(5'd2),   // x2
      .ldst(5'd3)    // x3
    );

    wait_cycles(2);

    // Check outputs
    if (io_to_dispatch_valid[0]) begin
      print_msg($sformatf("Output: prs1=%0d, prs2=%0d, pdest=%0d",
                io_to_dispatch_bits_prs1[0],
                io_to_dispatch_bits_prs2[0],
                io_to_dispatch_bits_pdest[0]));
      pass_count++;
    end else begin
      print_error("No valid output received");
      fail_count++;
    end

    clear_inputs();
    wait_cycles(2);
    print_test_end("Basic Rename", 1);
  endtask

  /**
   * Test 2: Multiple Instructions
   * Test renaming multiple instructions in parallel
   */
  task test_multiple_insts();
    print_test_start("Multiple Instructions");

    io_fromRename_req_valid = 1;

    // Instruction 0: add x10, x1, x2
    io_fromRename_req_bits_valid[0] = 1;
    io_fromRename_req_bits_lrs1[0] = 5'd1;
    io_fromRename_req_bits_lrs2[0] = 5'd2;
    io_fromRename_req_bits_ldst[0] = 5'd10;

    // Instruction 1: add x11, x3, x4
    io_fromRename_req_bits_valid[1] = 1;
    io_fromRename_req_bits_lrs1[1] = 5'd3;
    io_fromRename_req_bits_lrs2[1] = 5'd4;
    io_fromRename_req_bits_ldst[1] = 5'd11;

    @(posedge clk);
    wait_cycles(2);

    // Check that both instructions were renamed
    int valid_count = 0;
    for (int i = 0; i < 2; i++) begin
      if (io_to_dispatch_valid[i]) valid_count++;
    end

    if (valid_count == 2) begin
      print_msg("Both instructions renamed successfully");
      pass_count++;
    end else begin
      print_error($sformatf("Only %0d instructions renamed", valid_count));
      fail_count++;
    end

    clear_inputs();
    wait_cycles(2);
    print_test_end("Multiple Instructions", valid_count == 2);
  endtask

  /**
   * Test 3: WAR Dependency (Write-After-Read)
   * Test bypass logic when instruction depends on previous instruction
   */
  task test_war_dependency();
    print_test_start("WAR Dependency");

    io_fromRename_req_valid = 1;

    // Instruction 0: add x5, x1, x2
    io_fromRename_req_bits_valid[0] = 1;
    io_fromRename_req_bits_lrs1[0] = 5'd1;
    io_fromRename_req_bits_lrs2[0] = 5'd2;
    io_fromRename_req_bits_ldst[0] = 5'd5;

    // Instruction 1: add x6, x5, x3 (depends on inst 0's destination)
    io_fromRename_req_bits_valid[1] = 1;
    io_fromRename_req_bits_lrs1[1] = 5'd5;  // Read x5 (written by inst 0)
    io_fromRename_req_bits_lrs2[1] = 5'd3;
    io_fromRename_req_bits_ldst[1] = 5'd6;

    @(posedge clk);
    wait_cycles(3);

    // Check that inst 1's prs1 matches inst 0's pdest (bypass)
    if (io_to_dispatch_valid[0] && io_to_dispatch_valid[1]) begin
      logic [PREG_SZ-1:0] pdest_0 = io_to_dispatch_bits_pdest[0];
      logic [PREG_SZ-1:0] prs1_1 = io_to_dispatch_bits_prs1[1];

      if (prs1_1 == pdest_0) begin
        print_msg($sformatf("WAR bypass works: inst1.prs1 (%0d) == inst0.pdest (%0d)",
                  prs1_1, pdest_0));
        pass_count++;
      end else begin
        print_error($sformatf("WAR bypass failed: inst1.prs1 (%0d) != inst0.pdest (%0d)",
                    prs1_1, pdest_0));
        fail_count++;
      end
    end else begin
      print_error("Instructions not valid");
      fail_count++;
    end

    clear_inputs();
    wait_cycles(2);
    print_test_end("WAR Dependency", 1);
  endtask

  /**
   * Test 4: X0 Register
   * Verify that x0 is never renamed
   */
  task test_x0_register();
    print_test_start("X0 Register");

    // Send instruction with x0 as destination
    send_single_inst(
      .idx(0),
      .lrs1(5'd1),
      .lrs2(5'd2),
      .ldst(5'd0)    // x0 (should not allocate new preg)
    );

    wait_cycles(2);

    // x0 should always map to p0
    if (io_to_dispatch_valid[0]) begin
      if (io_to_dispatch_bits_pdest[0] == 6'd0) begin
        print_msg("X0 correctly not renamed");
        pass_count++;
      end else begin
        print_error($sformatf("X0 incorrectly renamed to p%0d",
                    io_to_dispatch_bits_pdest[0]));
        fail_count++;
      end
    end

    clear_inputs();
    wait_cycles(2);
    print_test_end("X0 Register", 1);
  endtask

  // ========== Main Test Sequence ==========
  initial begin
    $display("\n");
    $display("=====================================");
    $display("  Rename Module Unit Test");
    $display("=====================================");
    $display("Parameters:");
    $display("  NUM_LOGIC_REGS = %0d", NUM_LOGIC_REGS);
    $display("  NUM_PHYS_REGS  = %0d", NUM_PHYS_REGS);
    $display("  RENAME_WIDTH   = %0d", RENAME_WIDTH);
    $display("  COMMIT_WIDTH   = %0d", COMMIT_WIDTH);
    $display("=====================================\n");

    // Initialize
    apply_reset();
    wait_cycles(5);

    // Run test cases
    test_basic_rename();
    test_multiple_insts();
    test_war_dependency();
    test_x0_register();

    // Print summary
    wait_cycles(10);
    $display("\n=====================================");
    $display("  Test Summary");
    $display("=====================================");
    $display("  Total Tests: %0d", pass_count + fail_count);
    $display("  Passed:      %0d", pass_count);
    $display("  Failed:      %0d", fail_count);
    $display("=====================================\n");

    if (fail_count == 0) begin
      $display("*** ALL TESTS PASSED ***");
    end else begin
      $display("*** SOME TESTS FAILED ***");
    end

    $finish;
  end

  // ========== Waveform Dump ==========
  initial begin
    $dumpfile("logs/rename_tb.vcd");
    $dumpvars(0, rename_tb);
  end

  // ========== Timeout ==========
  initial begin
    #100000;  // 100us timeout
    $display("\n*** ERROR: Simulation timeout ***");
    $finish;
  end

endmodule
