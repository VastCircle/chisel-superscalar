// Disable optional compiler fault tables for the superscalar-only TSMC28
// model set. This is intentionally separate from the legacy v3/FDIP binder.
module tsmc28_superscalar_fault_sanitize #(
  parameter NUM_STUCK_AT = 20,
  parameter NUM_WORD_ADDR = 6,
  parameter NUM_BIT = 160
) (
  ref reg [NUM_WORD_ADDR-1:0] stuck0_addr [NUM_STUCK_AT:0],
  ref reg [NUM_WORD_ADDR-1:0] stuck1_addr [NUM_STUCK_AT:0],
  ref reg [NUM_BIT-1:0] stuck0_bit [NUM_STUCK_AT:0],
  ref reg [NUM_BIT-1:0] stuck1_bit [NUM_STUCK_AT:0]
);
  integer idx;
  initial begin
    #0.1;
    for (idx = 0; idx <= NUM_STUCK_AT; idx = idx + 1) begin
      stuck0_addr[idx] = {NUM_WORD_ADDR{1'bx}};
      stuck1_addr[idx] = {NUM_WORD_ADDR{1'bx}};
      stuck0_bit[idx] = {NUM_BIT{1'bx}};
      stuck1_bit[idx] = {NUM_BIT{1'bx}};
    end
  end
endmodule

bind superscalar_sram_1rw_64x8 tsmc28_superscalar_fault_sanitize #(
  .NUM_STUCK_AT(numStuckAt), .NUM_WORD_ADDR(numWordAddr), .NUM_BIT(numBit)
) tsmc28_superscalar_fault_sanitize_inst (stuckAt0Addr, stuckAt1Addr, stuckAt0Bit, stuckAt1Bit);
bind superscalar_sram_1rw_64x80 tsmc28_superscalar_fault_sanitize #(
  .NUM_STUCK_AT(numStuckAt), .NUM_WORD_ADDR(numWordAddr), .NUM_BIT(numBit)
) tsmc28_superscalar_fault_sanitize_inst (stuckAt0Addr, stuckAt1Addr, stuckAt0Bit, stuckAt1Bit);
bind superscalar_sram_1rw_64x112 tsmc28_superscalar_fault_sanitize #(
  .NUM_STUCK_AT(numStuckAt), .NUM_WORD_ADDR(numWordAddr), .NUM_BIT(numBit)
) tsmc28_superscalar_fault_sanitize_inst (stuckAt0Addr, stuckAt1Addr, stuckAt0Bit, stuckAt1Bit);
bind superscalar_sram_1rw_64x128 tsmc28_superscalar_fault_sanitize #(
  .NUM_STUCK_AT(numStuckAt), .NUM_WORD_ADDR(numWordAddr), .NUM_BIT(numBit)
) tsmc28_superscalar_fault_sanitize_inst (stuckAt0Addr, stuckAt1Addr, stuckAt0Bit, stuckAt1Bit);
bind superscalar_sram_1rw_256x8 tsmc28_superscalar_fault_sanitize #(
  .NUM_STUCK_AT(numStuckAt), .NUM_WORD_ADDR(numWordAddr), .NUM_BIT(numBit)
) tsmc28_superscalar_fault_sanitize_inst (stuckAt0Addr, stuckAt1Addr, stuckAt0Bit, stuckAt1Bit);
bind superscalar_sram_1rw_256x48 tsmc28_superscalar_fault_sanitize #(
  .NUM_STUCK_AT(numStuckAt), .NUM_WORD_ADDR(numWordAddr), .NUM_BIT(numBit)
) tsmc28_superscalar_fault_sanitize_inst (stuckAt0Addr, stuckAt1Addr, stuckAt0Bit, stuckAt1Bit);
bind superscalar_sram_1rw_256x80 tsmc28_superscalar_fault_sanitize #(
  .NUM_STUCK_AT(numStuckAt), .NUM_WORD_ADDR(numWordAddr), .NUM_BIT(numBit)
) tsmc28_superscalar_fault_sanitize_inst (stuckAt0Addr, stuckAt1Addr, stuckAt0Bit, stuckAt1Bit);
bind superscalar_sram_1rw_256x128 tsmc28_superscalar_fault_sanitize #(
  .NUM_STUCK_AT(numStuckAt), .NUM_WORD_ADDR(numWordAddr), .NUM_BIT(numBit)
) tsmc28_superscalar_fault_sanitize_inst (stuckAt0Addr, stuckAt1Addr, stuckAt0Bit, stuckAt1Bit);
bind superscalar_sram_1rw_1024x8 tsmc28_superscalar_fault_sanitize #(
  .NUM_STUCK_AT(numStuckAt), .NUM_WORD_ADDR(numWordAddr), .NUM_BIT(numBit)
) tsmc28_superscalar_fault_sanitize_inst (stuckAt0Addr, stuckAt1Addr, stuckAt0Bit, stuckAt1Bit);
bind superscalar_sram_1rw_8x256 tsmc28_superscalar_fault_sanitize #(
  .NUM_STUCK_AT(numStuckAt), .NUM_WORD_ADDR(numWordAddr), .NUM_BIT(numBit)
) tsmc28_superscalar_fault_sanitize_inst (stuckAt0Addr, stuckAt1Addr, stuckAt0Bit, stuckAt1Bit);
