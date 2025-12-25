/**
 * Rename Module Test Package
 * Provides common data structures and utilities for testing
 */

package rename_tb;

  // ========== Parameter Definitions ==========
  parameter NUM_LOGIC_REGS = 32;
  parameter NUM_PHYS_REGS = 64;
  parameter RENAME_WIDTH = 4;
  parameter COMMIT_WIDTH = 4;
  parameter LREG_SZ = 5;
  parameter PREG_SZ = 6;
  parameter FTQSIZE = 16;
  parameter ROBSIZE = 32;

  // ========== Typedef Structs ==========

  /**
   * Microinstruction from Decode stage
   */
  typedef struct packed {
    logic valid;
    logic [LREG_SZ-1:0] lrs1, lrs2, lrs3;
    logic [LREG_SZ-1:0] ldst;
    logic [31:0] inst;
    logic [63:0] pc;
  } DecodeInst;

  /**
   * Renamed Microinstruction to Dispatch
   */
  typedef struct packed {
    logic valid;
    logic [PREG_SZ-1:0] prs1, prs2, prs3;
    logic [PREG_SZ-1:0] pdest;
    logic [PREG_SZ-1:0] old_pdest;
    logic [31:0] inst;
    logic [63:0] pc;
  } RenamedInst;

  /**
   * Commit request structure
   */
  typedef struct packed {
    logic valid;
    logic [LREG_SZ-1:0] ldst;
    logic [PREG_SZ-1:0] pdest;
    logic [PREG_SZ-1:0] old_pdest;
  } CommitReq;

  // ========== Task Definitions ==========

  /**
   * Print test message
   */
  task automatic print_msg(string msg);
    $display("[%0t] %s", $time, msg);
  endtask

  /**
   * Print error message
   */
  task automatic print_error(string msg);
    $display("[%0t] ERROR: %s", $time, msg);
  endtask

  /**
   * Print test case start
   */
  task automatic print_test_start(string test_name);
    $display("\n========== Test: %s Start ==========", test_name);
  endtask

  /**
   * Print test case end
   */
  task automatic print_test_end(string test_name, bit passed);
    if (passed)
      $display("========== Test: %s PASSED ==========\n", test_name);
    else
      $display("========== Test: %s FAILED ==========\n", test_name);
  endtask

  /**
   * Assert with custom message
   */
  task automatic assert_equal(
    string name,
    logic [63:0] actual,
    logic [63:0] expected
  );
    if (actual !== expected) begin
      print_error($sformatf("%s: Expected 0x%x, Got 0x%x", name, expected, actual));
    end else begin
      print_msg($sformatf("%s: PASS (0x%x)", name, actual));
    end
  endtask

endpackage
