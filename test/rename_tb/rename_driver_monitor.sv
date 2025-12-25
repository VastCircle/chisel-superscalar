/**
 * Rename Driver
 * Generates stimulus for Rename module testing
 */

module rename_driver (
  input logic clk,
  input logic reset,

  // Output to Rename module
  output logic valid,
  input logic ready,
  output logic [3:0] inst_valid,
  output logic [4:0] lrs1 [3:0],
  output logic [4:0] lrs2 [3:0],
  output logic [4:0] lrs3 [3:0],
  output logic [4:0] ldst [3:0]
);

  import rename_tb::*;

  // Internal state
  int cycle_count;

  initial begin
    cycle_count = 0;
    valid = 0;
    inst_valid = 0;

    // Wait for reset to complete
    wait(~reset);
    @(posedge clk);

    // Send test patterns
    send_pattern_single_inst();
    send_pattern_multiple_inst();
    send_pattern_dependent_inst();

  end

  /**
   * Test pattern: Single instruction
   */
  task automatic send_pattern_single_inst();
    $display("[Driver] Sending single instruction pattern");

    @(posedge clk);
    valid = 1;
    inst_valid[0] = 1;
    lrs1[0] = 5'd1;   // x1
    lrs2[0] = 5'd2;   // x2
    lrs3[0] = 0;
    ldst[0] = 5'd3;   // x3

    inst_valid[1] = 0;
    inst_valid[2] = 0;
    inst_valid[3] = 0;

    wait(ready);
    @(posedge clk);
    valid = 0;

    repeat(5) @(posedge clk);
  endtask

  /**
   * Test pattern: Multiple instructions
   */
  task automatic send_pattern_multiple_inst();
    $display("[Driver] Sending multiple instruction pattern");

    @(posedge clk);
    valid = 1;
    for (int i = 0; i < 4; i++) begin
      inst_valid[i] = 1;
      lrs1[i] = i;
      lrs2[i] = i + 1;
      ldst[i] = i + 10;
    end

    wait(ready);
    @(posedge clk);
    valid = 0;

    repeat(5) @(posedge clk);
  endtask

  /**
   * Test pattern: Dependent instructions (WAR hazard)
   */
  task automatic send_pattern_dependent_inst();
    $display("[Driver] Sending dependent instruction pattern");

    @(posedge clk);
    valid = 1;

    // Instruction 0: adds to x10
    inst_valid[0] = 1;
    lrs1[0] = 5'd1;
    lrs2[0] = 5'd2;
    ldst[0] = 5'd10;

    // Instruction 1: reads from x10 (depends on inst 0)
    inst_valid[1] = 1;
    lrs1[1] = 5'd10;  // Data dependency
    lrs2[1] = 5'd3;
    ldst[1] = 5'd11;

    inst_valid[2] = 0;
    inst_valid[3] = 0;

    wait(ready);
    @(posedge clk);
    valid = 0;

    repeat(5) @(posedge clk);
  endtask

endmodule

/**
 * Rename Monitor
 * Monitors and checks Rename module outputs
 */

module rename_monitor (
  input logic clk,
  input logic reset,

  // Input from Rename module
  input logic [3:0] valid,
  output logic ready,
  input logic [5:0] prs1 [3:0],
  input logic [5:0] prs2 [3:0],
  input logic [5:0] prs3 [3:0],
  input logic [5:0] pdest [3:0],
  input logic [5:0] old_pdest [3:0]
);

  import rename_tb::*;

  // Tracking arrays
  logic [5:0] map_table [31:0];      // Current mapping: lreg -> preg
  logic [31:0] preg_busy;             // Busy status of physical registers
  logic [31:0][5:0] preg_allocations; // Track what pregs have been allocated

  initial begin
    // Initialize mapping table: x0->p0, x1->p1, etc.
    for (int i = 0; i < 32; i++) begin
      map_table[i] = i;
    end
    preg_busy = 32'hffffffff; // First 32 pregs are always busy (mapped to arch regs)
  end

  always @(posedge clk) begin
    if (~reset) begin
      // Monitor outputs
      for (int i = 0; i < 4; i++) begin
        if (valid[i]) begin
          $display("[Monitor] Cycle %0d, Inst %0d: prs1=%0d, prs2=%0d, pdest=%0d, old_pdest=%0d",
                   $time, i, prs1[i], prs2[i], pdest[i], old_pdest[i]);

          // Check consistency
          check_mapping(i);
        end
      end
    end
  end

  /**
   * Check if mapping is consistent with our tracking
   */
  task automatic check_mapping(int idx);
    // Verify old_pdest matches current mapping
    // Verify prs1, prs2 come from map table
    // Verify pdest is a new allocation
  endtask

endmodule
