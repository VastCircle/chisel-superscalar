// VCS-only helper for TSMC functional models. Global +initreg+random would
// otherwise turn the model's optional fault-injection tables into active,
// random stuck-at defects. Keep the tables inactive unless a test explicitly
// injects a fault through the model's injectSA task.
module tsmc28_fault_sanitize #(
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
bind fdip_sram_1rw_64x160 tsmc28_fault_sanitize #(
  .NUM_STUCK_AT(numStuckAt), .NUM_WORD_ADDR(numWordAddr), .NUM_BIT(numBit)
) tsmc28_fault_sanitize_inst (stuckAt0Addr, stuckAt1Addr, stuckAt0Bit, stuckAt1Bit);
bind fdip_sram_1rw_64x176 tsmc28_fault_sanitize #(
  .NUM_STUCK_AT(numStuckAt), .NUM_WORD_ADDR(numWordAddr), .NUM_BIT(numBit)
) tsmc28_fault_sanitize_inst (stuckAt0Addr, stuckAt1Addr, stuckAt0Bit, stuckAt1Bit);

bind fdip_sram_1rw_512x45 tsmc28_fault_sanitize #(
  .NUM_STUCK_AT(numStuckAt), .NUM_WORD_ADDR(numWordAddr), .NUM_BIT(numBit)
) tsmc28_fault_sanitize_inst (stuckAt0Addr, stuckAt1Addr, stuckAt0Bit, stuckAt1Bit);

bind v3_sram_1rw_256x64 tsmc28_fault_sanitize #(
  .NUM_STUCK_AT(numStuckAt), .NUM_WORD_ADDR(numWordAddr), .NUM_BIT(numBit)
) tsmc28_fault_sanitize_inst (stuckAt0Addr, stuckAt1Addr, stuckAt0Bit, stuckAt1Bit);

bind fdip_sram_1rw_1024x136 tsmc28_fault_sanitize #(
  .NUM_STUCK_AT(numStuckAt), .NUM_WORD_ADDR(numWordAddr), .NUM_BIT(numBit)
) tsmc28_fault_sanitize_inst (stuckAt0Addr, stuckAt1Addr, stuckAt0Bit, stuckAt1Bit);

bind fdip_sram_1rw_8192x64 tsmc28_fault_sanitize #(
  .NUM_STUCK_AT(numStuckAt), .NUM_WORD_ADDR(numWordAddr), .NUM_BIT(numBit)
) tsmc28_fault_sanitize_inst (stuckAt0Addr, stuckAt1Addr, stuckAt0Bit, stuckAt1Bit);
