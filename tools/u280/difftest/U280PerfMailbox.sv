`timescale 1ns/1ps
// Independent result capture for the U280 baseline performance mode.
// CPU and reference clocks share a root; the CPU clock may stop in verify mode.
module U280PerfMailbox #(
  parameter integer LOG_BYTES = 4096,
  parameter integer CLOCK_HZ = 50000000
) (
  input wire ref_clk,
  input wire ref_reset,
  input wire cpu_clk,
  input wire cpu_reset,
  input wire perf_request,
  input wire diff_clock_enable,
  input wire [15:0] read_index,
  input wire uart_valid,
  input wire [7:0] uart_char,
  output reg perf_mode = 1'b0,
  output reg [31:0] read_data
);
  localparam integer ADDR_W = $clog2(LOG_BYTES);
  localparam integer COUNT_W = ADDR_W + 1;
  localparam integer WORD_ADDR_W = ADDR_W - 2;
  localparam integer LOG_WORDS = LOG_BYTES / 4;
  localparam [COUNT_W-1:0] CAPACITY = COUNT_W'(LOG_BYTES);
  localparam [31:0] LOG_END_INDEX = 32'h00000100 + LOG_WORDS;

`ifndef SYNTHESIS
  initial begin
    if (LOG_BYTES < 8 || LOG_BYTES > 65536 || (LOG_BYTES & (LOG_BYTES - 1)) != 0)
      $fatal(1, "LOG_BYTES must be a power of two in [8, 65536]");
  end
`endif

  // Only change BUFGCE's override while the actual processor reset is held.
  // The request remains software-visible in GPIO even when a live change is
  // ignored. Software must read back the effective mode from this mailbox.
  always @(posedge ref_clk) begin
    if (ref_reset)
      perf_mode <= 1'b0;
    else if (cpu_reset)
      perf_mode <= perf_request;
  end

  (* ram_style = "block" *) reg [31:0] console_mem [0:LOG_WORDS-1];
  reg [COUNT_W-1:0] write_count = {COUNT_W{1'b0}};
  reg [COUNT_W-1:0] write_gray = {COUNT_W{1'b0}};
  wire [COUNT_W-1:0] next_write_count = write_count + {{(COUNT_W-1){1'b0}}, 1'b1};
  wire [WORD_ADDR_W-1:0] write_word = write_count[ADDR_W-1:2];
  reg done_cpu = 1'b0;
  reg overflow_cpu = 1'b0;
  reg [63:0] core_cycles = 64'b0;

  // Never feed console capacity or host readiness back to the processor.
  // ASCII EOT is sent by the performance runtime after its final output.
  // It freezes the log/counter snapshot; EOT itself is not part of the log.
  always @(posedge cpu_clk) begin
    if (cpu_reset) begin
      write_count <= {COUNT_W{1'b0}};
      write_gray <= {COUNT_W{1'b0}};
      done_cpu <= 1'b0;
      overflow_cpu <= 1'b0;
      core_cycles <= 64'b0;
    end else if (!done_cpu) begin
      core_cycles <= core_cycles + 64'd1;
      if (uart_valid) begin
        if (uart_char == 8'h04) begin
          done_cpu <= 1'b1;
        end else if (write_count < CAPACITY) begin
          console_mem[write_word][8*write_count[1:0] +: 8] <= uart_char;
          write_count <= next_write_count;
          write_gray <= next_write_count ^ (next_write_count >> 1);
        end else begin
          overflow_cpu <= 1'b1;
        end
      end
    end
  end

  (* ASYNC_REG = "TRUE" *) reg [COUNT_W-1:0] count_gray_meta = {COUNT_W{1'b0}};
  (* ASYNC_REG = "TRUE" *) reg [COUNT_W-1:0] count_gray_sync = {COUNT_W{1'b0}};
  (* ASYNC_REG = "TRUE" *) reg done_meta = 1'b0;
  (* ASYNC_REG = "TRUE" *) reg done_sync = 1'b0;
  (* ASYNC_REG = "TRUE" *) reg overflow_meta = 1'b0;
  (* ASYNC_REG = "TRUE" *) reg overflow_sync = 1'b0;
  reg [63:0] ref_cycles = 64'b0;
  reg [63:0] completed_ref_cycles = 64'b0;

  always @(posedge ref_clk) begin
    if (ref_reset || cpu_reset) begin
      count_gray_meta <= {COUNT_W{1'b0}};
      count_gray_sync <= {COUNT_W{1'b0}};
      done_meta <= 1'b0;
      done_sync <= 1'b0;
      overflow_meta <= 1'b0;
      overflow_sync <= 1'b0;
      ref_cycles <= 64'b0;
      completed_ref_cycles <= 64'b0;
    end else begin
      count_gray_meta <= write_gray;
      count_gray_sync <= count_gray_meta;
      done_meta <= done_cpu;
      done_sync <= done_meta;
      overflow_meta <= overflow_cpu;
      overflow_sync <= overflow_meta;
      if (!done_sync)
        ref_cycles <= ref_cycles + 64'd1;
      if (done_meta && !done_sync)
        completed_ref_cycles <= ref_cycles + 64'd1;
    end
  end

  function [COUNT_W-1:0] gray_to_binary;
    input [COUNT_W-1:0] gray;
    integer bit_index;
    begin
      gray_to_binary[COUNT_W-1] = gray[COUNT_W-1];
      for (bit_index = COUNT_W-2; bit_index >= 0; bit_index = bit_index-1)
        gray_to_binary[bit_index] = gray_to_binary[bit_index+1] ^ gray[bit_index];
    end
  endfunction

  wire [COUNT_W-1:0] visible_count = gray_to_binary(count_gray_sync);
  wire [WORD_ADDR_W-1:0] selected_word = WORD_ADDR_W'(read_index - 16'h0100);
  reg [31:0] console_read_data;
  always @(posedge ref_clk) begin
    console_read_data <= console_mem[selected_word];
  end

  // Register indices, selected by GPIO output[31:16]; GPIO2 is read-only.
  // A GPIO write/readback plus two GPIO2 reads covers the RAM read latency.
  // Multi-bit core_cycles is exposed only after synchronized completion;
  // the source snapshot is then stable and no atomic live read is required.
  always @* begin
    read_data = 32'b0;
    case (read_index)
      16'h0000: read_data = 32'h55325031; // U2P1, mailbox ABI v1
      16'h0001: read_data = {27'b0, diff_clock_enable, cpu_reset,
                            overflow_sync, done_sync, perf_mode};
      16'h0002: read_data = {{(32-COUNT_W){1'b0}}, visible_count};
      16'h0003: read_data = LOG_BYTES;
      16'h0004: read_data = done_sync ? core_cycles[31:0] : 32'b0;
      16'h0005: read_data = done_sync ? core_cycles[63:32] : 32'b0;
      16'h0006: read_data = done_sync ? completed_ref_cycles[31:0] : 32'b0;
      16'h0007: read_data = done_sync ? completed_ref_cycles[63:32] : 32'b0;
      16'h0008: read_data = ref_cycles[31:0];
      16'h0009: read_data = ref_cycles[63:32];
      16'h000a: read_data = CLOCK_HZ;
      default: begin
        if ({16'b0, read_index} >= 32'h00000100 &&
            {16'b0, read_index} < LOG_END_INDEX)
          read_data = console_read_data;
      end
    endcase
  end
endmodule
