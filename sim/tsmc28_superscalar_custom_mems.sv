// TSMC28 wrappers for the logical memories that cannot be tiled uniformly by
// the Chipyard MacroCompiler. All ports retain one-cycle synchronous SRAM Q.

module meta_ext (
  input  [7:0]   RW0_addr,
  input          RW0_clk,
  input  [135:0] RW0_wdata,
  output [135:0] RW0_rdata,
  input          RW0_en,
  input          RW0_wmode,
  input  [3:0]   RW0_wmask
);
  wire [127:0] low_bweb = {
    {26{~RW0_wmask[3]}},
    {34{~RW0_wmask[2]}},
    {34{~RW0_wmask[1]}},
    {34{~RW0_wmask[0]}}
  };
  wire [7:0] high_bweb = {8{~RW0_wmask[3]}};

  superscalar_sram_1rw_256x128 low (
    .A(RW0_addr), .CLK(RW0_clk), .CEB(~RW0_en), .WEB(~RW0_wmode),
    .D(RW0_wdata[127:0]), .Q(RW0_rdata[127:0]), .BWEB(low_bweb),
    .RTSEL(2'b00), .WTSEL(2'b00)
  );
  superscalar_sram_1rw_256x8 high (
    .A(RW0_addr), .CLK(RW0_clk), .CEB(~RW0_en), .WEB(~RW0_wmode),
    .D(RW0_wdata[135:128]), .Q(RW0_rdata[135:128]), .BWEB(high_bweb),
    .RTSEL(2'b00), .WTSEL(2'b00)
  );
endmodule

module btb_0_ext (
  input  [7:0]  RW0_addr,
  input         RW0_clk,
  input  [51:0] RW0_wdata,
  output [51:0] RW0_rdata,
  input         RW0_en,
  input         RW0_wmode,
  input  [3:0]  RW0_wmask
);
  wire [47:0] low_bweb = {
    {9{~RW0_wmask[3]}},
    {13{~RW0_wmask[2]}},
    {13{~RW0_wmask[1]}},
    {13{~RW0_wmask[0]}}
  };
  wire [7:0] high_bweb = {4'b1111, {4{~RW0_wmask[3]}}};
  wire [7:0] high_wdata = {4'b0000, RW0_wdata[51:48]};
  wire [7:0] high_rdata;

  superscalar_sram_1rw_256x48 low (
    .A(RW0_addr), .CLK(RW0_clk), .CEB(~RW0_en), .WEB(~RW0_wmode),
    .D(RW0_wdata[47:0]), .Q(RW0_rdata[47:0]), .BWEB(low_bweb),
    .RTSEL(2'b00), .WTSEL(2'b00)
  );
  superscalar_sram_1rw_256x8 high (
    .A(RW0_addr), .CLK(RW0_clk), .CEB(~RW0_en), .WEB(~RW0_wmode),
    .D(high_wdata), .Q(high_rdata), .BWEB(high_bweb),
    .RTSEL(2'b00), .WTSEL(2'b00)
  );
  assign RW0_rdata[51:48] = high_rdata[3:0];
endmodule

module data_evict_ext (
  input  [1:0]   RW0_addr,
  input          RW0_clk,
  input  [511:0] RW0_wdata,
  output [511:0] RW0_rdata,
  input          RW0_en,
  input          RW0_wmode,
  input  [63:0]  RW0_wmask
);
  wire [255:0] low_bweb;
  wire [255:0] high_bweb;
  wire [2:0] physical_addr = {1'b0, RW0_addr};
  wire [255:0] low_rdata;
  wire [255:0] high_rdata;
  genvar lane;
  generate
    for (lane = 0; lane < 32; lane = lane + 1) begin: mask_expand
      assign low_bweb[lane * 8 +: 8] = {8{~RW0_wmask[lane]}};
      assign high_bweb[lane * 8 +: 8] = {8{~RW0_wmask[lane + 32]}};
    end
  endgenerate

  superscalar_sram_1rw_8x256 low (
    .A(physical_addr), .CLK(RW0_clk), .CEB(~RW0_en), .WEB(~RW0_wmode),
    .D(RW0_wdata[255:0]), .Q(low_rdata), .BWEB(low_bweb),
    .RTSEL(2'b10), .WTSEL(2'b00)
  );
  superscalar_sram_1rw_8x256 high (
    .A(physical_addr), .CLK(RW0_clk), .CEB(~RW0_en), .WEB(~RW0_wmode),
    .D(RW0_wdata[511:256]), .Q(high_rdata), .BWEB(high_bweb),
    .RTSEL(2'b10), .WTSEL(2'b00)
  );
  assign RW0_rdata = {high_rdata, low_rdata};
endmodule
