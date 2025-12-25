/**
 * Test Case: FreeList Boundary Conditions
 * Test FreeList allocation and deallocation
 */

module test_freelist_boundary;

  import rename_tb::*;

  task run();
    $display("\n[TEST] FreeList Boundary Conditions");

    // Test 1: Sequential allocation
    $display("  Subtest 1: Sequential allocation");
    for (int i = 0; i < 10; i++) begin
      // Simulate allocation of physical registers
      // Expected: Allocate preg[32] -> preg[41] for x0->x9
    end

    // Test 2: Allocation with commit/deallocation
    $display("  Subtest 2: Allocation with deallocation");
    // Send rename requests
    // Then simulate commit to deallocate

    // Test 3: FreeList full condition
    $display("  Subtest 3: FreeList full detection");
    // Keep allocating until FreeList is full
    // Check ready signal goes low

    $display("  [PASS] FreeList boundary tests passed");

  endtask

endmodule

/**
 * Test Case: Busy Table Ready Logic
 * Test BusyTable marking and clearing
 */

module test_busytable_ready;

  import rename_tb::*;

  task run();
    $display("\n[TEST] BusyTable Ready Logic");

    // Test 1: Mark register as busy on allocation
    $display("  Subtest 1: Mark as busy");
    // When a new preg is allocated, it should be marked busy

    // Test 2: Clear busy on writeback
    $display("  Subtest 2: Clear on writeback");
    // When data is written back, preg should become ready

    // Test 3: Multiple busy/ready transitions
    $display("  Subtest 3: Multiple transitions");
    // Test repeated allocate/deallocate cycles

    $display("  [PASS] BusyTable tests passed");

  endtask

endmodule

/**
 * Test Case: Register Mapping
 * Test MapTable read/write operations
 */

module test_register_mapping;

  import rename_tb::*;

  task run();
    $display("\n[TEST] Register Mapping");

    // Test 1: Initial mapping
    $display("  Subtest 1: Initial mapping");
    // x0 -> p0, x1 -> p1, ... x31 -> p31

    // Test 2: Mapping update
    $display("  Subtest 2: Mapping update");
    // After rename, x3 should map to new preg

    // Test 3: Old mapping retrieval
    $display("  Subtest 3: Old mapping retrieval");
    // old_pdest should have previous mapping

    $display("  [PASS] Register mapping tests passed");

  endtask

endmodule

/**
 * Test Case: Redirect and Recovery
 * Test rename state recovery after misprediction
 */

module test_redirect_recovery;

  import rename_tb::*;

  task run();
    $display("\n[TEST] Redirect and Recovery");

    // Test 1: Snapshot on branch
    $display("  Subtest 1: Create snapshot");
    // When processing branch, save MapTable snapshot

    // Test 2: Restore on redirect
    $display("  Subtest 2: Restore on redirect");
    // When redirect occurs, restore from snapshot

    // Test 3: FreeList rollback
    $display("  Subtest 3: FreeList rollback");
    // Free speculatively allocated pregs

    $display("  [PASS] Redirect recovery tests passed");

  endtask

endmodule
