`timescale 1ns/1ps
module tb;
  reg ref_clk = 1'b0;
  always #10 ref_clk = ~ref_clk;
  reg ref_reset = 1'b1;
  reg cpu_reset = 1'b1;
  reg perf_request = 1'b0;
  reg diff_clock_enable = 1'b1;
  reg [15:0] read_index = 16'b0;
  reg uart_valid = 1'b0;
  reg [7:0] uart_char = 8'b0;
  wire perf_mode;
  wire [31:0] read_data;
  reg gate_latched = 1'b1;
  always @(negedge ref_clk)
    gate_latched <= diff_clock_enable | perf_mode;
  wire cpu_clk = ref_clk & gate_latched;
  integer cpu_edges = 0;
  always @(posedge cpu_clk) cpu_edges = cpu_edges + 1;

  U280PerfMailbox #(.LOG_BYTES(16)) dut (
    .ref_clk(ref_clk), .ref_reset(ref_reset), .cpu_clk(cpu_clk),
    .cpu_reset(cpu_reset), .perf_request(perf_request),
    .diff_clock_enable(diff_clock_enable), .read_index(read_index),
    .uart_valid(uart_valid), .uart_char(uart_char),
    .perf_mode(perf_mode), .read_data(read_data)
  );

  integer checks = 0;
  task check;
    input condition;
    input [8*120-1:0] message;
    begin
      if (condition !== 1'b1) $fatal(1, "%0s at %0t", message, $time);
      checks = checks + 1;
    end
  endtask

  task reset_case;
    input requested_mode;
    begin
      @(negedge ref_clk);
      diff_clock_enable = 1'b1;
      cpu_reset = 1'b1;
      uart_valid = 1'b0;
      perf_request = requested_mode;
      repeat (6) @(negedge ref_clk);
      check(perf_mode == requested_mode, "mode must follow request while CPU reset is held");
      cpu_reset = 1'b0;
      repeat (4) @(negedge ref_clk);
    end
  endtask

  task send_char;
    input [7:0] value;
    begin
      @(negedge cpu_clk); uart_valid = 1'b1; uart_char = value;
      @(negedge cpu_clk); uart_valid = 1'b0;
    end
  endtask

  task read_word;
    input [15:0] index;
    output [31:0] value;
    begin
      @(negedge ref_clk); read_index = index;
      repeat (3) @(posedge ref_clk);
      #1 value = read_data;
    end
  endtask

  integer before_edges;
  integer n;
  reg [31:0] value;
  reg [31:0] low_word;
  reg [31:0] high_word;
  reg [63:0] core_count;
  reg [63:0] ref_count;
  initial begin
    #200000 $fatal(1, "test watchdog");
  end
  initial begin
    repeat (4) @(negedge ref_clk);
    ref_reset = 1'b0;
    reset_case(1'b0);
    read_word(16'h0000, value); check(value == 32'h55325031, "ABI magic");
    read_word(16'h0003, value); check(value == 16, "log capacity");
    read_word(16'h0004, value); check(value == 0, "live cross-domain snapshot is hidden before completion");

    // Verification behavior is preserved: a blocked stream can stop the CPU.
    @(negedge ref_clk); diff_clock_enable = 1'b0;
    repeat (3) @(negedge ref_clk); before_edges = cpu_edges;
    repeat (30) @(negedge ref_clk);
    check(cpu_edges == before_edges, "verify mode must retain DiffTest gating");
    perf_request = 1'b1;
    repeat (8) @(negedge ref_clk);
    check(perf_mode == 0, "request cannot change the active mode while CPU runs");
    check(cpu_edges == before_edges, "ignored live mode request cannot restart the clock");

    // No host consumes DiffTest in this phase. Clock and UART must progress.
    reset_case(1'b1);
    @(negedge ref_clk); diff_clock_enable = 1'b0;
    repeat (3) @(negedge ref_clk); before_edges = cpu_edges;
    repeat (40) @(negedge ref_clk);
    check(cpu_edges - before_edges == 40, "performance mode runs every reference cycle under permanent backpressure");
    perf_request = 1'b0;
    repeat (10) @(negedge ref_clk);
    check(perf_mode == 1, "performance mode cannot be disabled live");
    send_char("A"); send_char("B"); send_char("C"); send_char("D"); send_char("E");
    send_char(8'h04);
    repeat (6) @(negedge ref_clk);
    read_word(16'h0001, value);
    check(value[2:0] == 3'b011, "completion, effective mode and no-overflow flags");
    read_word(16'h0002, value); check(value == 5, "partial final log word length excludes EOT");
    read_word(16'h0100, value); check(value == 32'h44434241, "little-endian packed console word");
    read_word(16'h0101, value); check(value[7:0] == "E", "partial word byte is retained");
    read_word(16'h0004, low_word); read_word(16'h0005, high_word); core_count = {high_word,low_word};
    read_word(16'h0006, low_word); read_word(16'h0007, high_word); ref_count = {high_word,low_word};
    check(core_count > 0 && ref_count >= core_count && ref_count-core_count <= 8, "independent counters confirm continuous CPU clock");
    send_char("Z");
    read_word(16'h0002, value); check(value == 5, "log freezes after completion");
    read_word(16'h0004, value); check(value == core_count[31:0], "core snapshot freezes after completion");

    // Reset clears metadata without clearing the BRAM contents.
    reset_case(1'b1);
    read_word(16'h0002, value); check(value == 0, "reset clears byte count");
    read_word(16'h0001, value); check(value[2:1] == 0, "reset clears done and overflow");
    // Back-to-back accepted bytes exercise the Gray counter and every byte lane.
    @(negedge cpu_clk); uart_valid = 1'b1;
    for (n = 0; n < 16; n = n+1) begin
      uart_char = 8'h61 + 8'(n);
      @(negedge cpu_clk);
    end
    uart_char = "X"; @(negedge cpu_clk);
    uart_char = 8'h04; @(negedge cpu_clk); uart_valid = 1'b0;
    repeat (6) @(negedge ref_clk);
    read_word(16'h0001, value); check(value[2:0] == 3'b111, "overflow is explicit and EOT still completes");
    read_word(16'h0002, value); check(value == 16, "full log count saturates instead of wrapping");
    read_word(16'h0100, value); check(value == 32'h64636261, "overflow does not overwrite old data");
    read_word(16'h0103, value); check(value == 32'h706f6e6d, "last full word retains byte ordering");
    read_word(16'hffff, value); check(value == 0, "unmapped register reads zero");

    // Readback still works when verification-mode CPU clocks stop.
    reset_case(1'b0);
    send_char("Q"); send_char(8'h04);
    @(negedge ref_clk); diff_clock_enable = 1'b0;
    repeat (8) @(negedge ref_clk);
    read_word(16'h0002, value); check(value == 1, "console length crosses while CPU stopped");
    read_word(16'h0100, value); check(value[7:0] == "Q", "reference-side RAM reads do not need CPU clocks");
    read_word(16'h0006, low_word); read_word(16'h0007, high_word); ref_count = {high_word,low_word};
    read_word(16'h0004, low_word); read_word(16'h0005, high_word); core_count = {high_word,low_word};
    check(ref_count >= core_count, "snapshot counters remain coherent when the core stops");
    $display("PASS U280PerfMailbox: %0d self-checks", checks);
    $finish;
  end
endmodule
