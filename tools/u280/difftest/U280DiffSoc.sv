`timescale 1ns/1ps
module U280DiffSoc (
  (* X_INTERFACE_INFO = "xilinx.com:signal:clock:1.0 ref_clk CLK" *)
  (* X_INTERFACE_PARAMETER = "XIL_INTERFACENAME ref_clk, ASSOCIATED_BUSIF M_AXIS_DIFF, FREQ_HZ 50000000" *)
  input wire ref_clk,
  (* X_INTERFACE_INFO = "xilinx.com:signal:reset:1.0 reset RST" *)
  (* X_INTERFACE_PARAMETER = "XIL_INTERFACENAME reset, POLARITY ACTIVE_HIGH" *)
  input wire reset,
  (* X_INTERFACE_INFO = "xilinx.com:signal:reset:1.0 ref_reset RST" *)
  (* X_INTERFACE_PARAMETER = "XIL_INTERFACENAME ref_reset, POLARITY ACTIVE_HIGH" *)
  input wire ref_reset,
  input wire [31:0] perf_control,
  output wire [31:0] perf_read_data,
  (* X_INTERFACE_INFO = "xilinx.com:signal:clock:1.0 cpu_clk CLK" *)
  (* X_INTERFACE_PARAMETER = "XIL_INTERFACENAME cpu_clk, ASSOCIATED_BUSIF M_AXI_MEM, ASSOCIATED_RESET reset, FREQ_HZ 50000000" *)
  output wire cpu_clk,

  output wire u280Debug_stallTrigger,
  output wire [31:0] u280Debug_noCommitCycles,
  output wire [63:0] u280Debug_lastCommitPc,
  output wire u280Debug_backend_commitValid,
  output wire [63:0] u280Debug_backend_commitPc,
  output wire [3:0] u280Debug_backend_load_stageValid,
  output wire [3:0] u280Debug_backend_load_stageReady,
  output wire [63:0] u280Debug_backend_load_stageVaddr_0,
  output wire [63:0] u280Debug_backend_load_stageVaddr_1,
  output wire [63:0] u280Debug_backend_load_stageVaddr_2,
  output wire [63:0] u280Debug_backend_load_stageVaddr_3,
  output wire [63:0] u280Debug_backend_load_stagePaddr_0,
  output wire [63:0] u280Debug_backend_load_stagePaddr_1,
  output wire [63:0] u280Debug_backend_load_stagePaddr_2,
  output wire [63:0] u280Debug_backend_load_stagePaddr_3,
  output wire [15:0] u280Debug_backend_load_status,
  output wire [3:0] u280Debug_backend_load_replayCause,
  output wire u280Debug_backend_mgu_reqValid,
  output wire u280Debug_backend_mgu_reqReady,
  output wire [63:0] u280Debug_backend_mgu_reqPc,
  output wire [2:0] u280Debug_backend_mgu_mulStageValid,
  output wire u280Debug_backend_mgu_divReqReady,
  output wire u280Debug_backend_mgu_divRespValid,
  output wire u280Debug_backend_mgu_writebackValid,
  output wire [63:0] u280Debug_backend_mgu_writebackPc,

  output wire u280Debug_backend_issue_divCandidateValid,
  output wire [3:0] u280Debug_backend_issue_divCandidateIndex,
  output wire [63:0] u280Debug_backend_issue_divCandidatePc,
  output wire [5:0] u280Debug_backend_issue_divCandidateRobPtr,
  output wire [6:0] u280Debug_backend_issue_divCandidatePsrc1,
  output wire [6:0] u280Debug_backend_issue_divCandidatePsrc2,
  output wire [10:0] u280Debug_backend_issue_divCandidateFuMask,
  output wire [1:0] u280Debug_backend_issue_divCandidateSourceReady,
  output wire [1:0] u280Debug_backend_issue_divCandidateWakeup,
  output wire u280Debug_backend_issue_divCandidateIssueReady,
  output wire [4:0] u280Debug_backend_issue_divCandidatePortMatch,
  output wire [4:0] u280Debug_backend_issue_divCandidatePortEligible,
  output wire [4:0] u280Debug_backend_issue_divCandidatePortMask,
  output wire [4:0] u280Debug_backend_issue_portValid,
  output wire [4:0] u280Debug_backend_issue_portReady,

  output wire [5:0] u280Debug_backend_robHead_ptr,
  output wire [63:0] u280Debug_backend_robHead_pc,
  output wire [31:0] u280Debug_backend_robHead_inst,
  output wire [6:0] u280Debug_backend_robHead_flags,
  output wire [3:0] u280Debug_backend_robHead_stqPtr,

  output wire [25:0] u280Debug_backend_store_unit_0_control,
  output wire [63:0] u280Debug_backend_store_unit_0_stagePc_0,
  output wire [63:0] u280Debug_backend_store_unit_0_stagePc_1,
  output wire [63:0] u280Debug_backend_store_unit_0_stagePc_2,
  output wire [63:0] u280Debug_backend_store_unit_0_stagePc_3,
  output wire [39:0] u280Debug_backend_store_unit_0_stageVaddr_0,
  output wire [39:0] u280Debug_backend_store_unit_0_stageVaddr_1,
  output wire [39:0] u280Debug_backend_store_unit_0_stageVaddr_2,
  output wire [31:0] u280Debug_backend_store_unit_0_stagePaddr,
  output wire [5:0] u280Debug_backend_store_unit_0_stageRobPtr_0,
  output wire [5:0] u280Debug_backend_store_unit_0_stageRobPtr_1,
  output wire [5:0] u280Debug_backend_store_unit_0_stageRobPtr_2,
  output wire [5:0] u280Debug_backend_store_unit_0_stageRobPtr_3,
  output wire [3:0] u280Debug_backend_store_unit_0_stageStqPtr_0,
  output wire [3:0] u280Debug_backend_store_unit_0_stageStqPtr_1,
  output wire [3:0] u280Debug_backend_store_unit_0_stageStqPtr_2,
  output wire [3:0] u280Debug_backend_store_unit_0_stageStqPtr_3,

  output wire [7:0] u280Debug_backend_store_queue_valid,
  output wire [7:0] u280Debug_backend_store_queue_committed,
  output wire [7:0] u280Debug_backend_store_queue_vaddrValid,
  output wire [7:0] u280Debug_backend_store_queue_paddrValid,
  output wire [7:0] u280Debug_backend_store_queue_dataValid,
  output wire [3:0] u280Debug_backend_store_queue_allocPtr,
  output wire [3:0] u280Debug_backend_store_queue_drainPtr,
  output wire [15:0] u280Debug_backend_store_queue_control,
  output wire [63:0] u280Debug_backend_store_queue_headPc,
  output wire [5:0] u280Debug_backend_store_queue_headRobPtr,
  output wire [3:0] u280Debug_backend_store_queue_headStqPtr,
  output wire [39:0] u280Debug_backend_store_queue_headVaddr,
  output wire [31:0] u280Debug_backend_store_queue_headPaddr,
  output wire [63:0] u280Debug_backend_store_queue_headData,
  output wire [7:0] u280Debug_backend_store_queue_headMask,
  output wire u280Debug_backend_store_queue_dgenValid,
  output wire u280Debug_backend_store_queue_dgenReady,
  output wire [2:0] u280Debug_backend_store_queue_dgenIndex,
  output wire [63:0] u280Debug_backend_store_queue_dgenData,

  output wire [1:0] u280Debug_backend_store_sbuffer_state,
  output wire [3:0] u280Debug_backend_store_sbuffer_entryValid,
  output wire [3:0] u280Debug_backend_store_sbuffer_entryInflight,
  output wire [3:0] u280Debug_backend_store_sbuffer_entrySameBlock,
  output wire [11:0] u280Debug_backend_store_sbuffer_control,
  output wire [31:0] u280Debug_backend_store_sbuffer_enqPaddr,
  output wire [63:0] u280Debug_backend_store_sbuffer_enqData,
  output wire [7:0] u280Debug_backend_store_sbuffer_enqMask,
  output wire [31:0] u280Debug_backend_store_sbuffer_dcachePaddr,
  output wire [1:0] u280Debug_backend_store_sbuffer_dcacheId,
  output wire [1:0] u280Debug_backend_store_sbuffer_responseId,

  output wire [27:0] u280Debug_lsu_ctrl,
  output wire [255:0] u280Debug_lsu_vaddr,
  output wire [255:0] u280Debug_lsu_paddr,
  output wire [7:0] u280Debug_mgu_ctrl,
  output wire [13:0] u280Debug_ddr_ar_ctrl,
  output wire [8:0] u280Debug_ddr_r_ctrl,
  output wire [13:0] u280Debug_ddr_aw_ctrl,
  output wire [34:0] u280Debug_ddr_w_ctrl,
  output wire [7:0] u280Debug_ddr_b_ctrl,
  output wire [33:0] u280Debug_ddr_araddr,
  output wire [255:0] u280Debug_ddr_rdata,
  output wire [33:0] u280Debug_ddr_awaddr,
  output wire [255:0] u280Debug_ddr_wdata,

  (* X_INTERFACE_PARAMETER = "XIL_INTERFACENAME M_AXIS_DIFF, TDATA_NUM_BYTES 64, HAS_TKEEP 1, HAS_TLAST 1" *)
  (* X_INTERFACE_INFO = "xilinx.com:interface:axis:1.0 M_AXIS_DIFF TDATA" *)
  output wire [511:0] M_AXIS_DIFF_tdata,
  (* X_INTERFACE_INFO = "xilinx.com:interface:axis:1.0 M_AXIS_DIFF TKEEP" *)
  output wire [63:0] M_AXIS_DIFF_tkeep,
  (* X_INTERFACE_INFO = "xilinx.com:interface:axis:1.0 M_AXIS_DIFF TLAST" *)
  output wire M_AXIS_DIFF_tlast,
  (* X_INTERFACE_INFO = "xilinx.com:interface:axis:1.0 M_AXIS_DIFF TVALID" *)
  output wire M_AXIS_DIFF_tvalid,
  (* X_INTERFACE_INFO = "xilinx.com:interface:axis:1.0 M_AXIS_DIFF TREADY" *)
  input wire M_AXIS_DIFF_tready,

  (* X_INTERFACE_PARAMETER = "XIL_INTERFACENAME M_AXI_MEM, PROTOCOL AXI4, ADDR_WIDTH 34, DATA_WIDTH 256, ID_WIDTH 4, HAS_BURST 1, HAS_CACHE 1, HAS_LOCK 1, HAS_PROT 1, HAS_QOS 1, HAS_WSTRB 1, HAS_BRESP 1, HAS_RRESP 1, MAX_BURST_LENGTH 256, READ_WRITE_MODE READ_WRITE" *)
  (* X_INTERFACE_INFO = "xilinx.com:interface:aximm:1.0 M_AXI_MEM AWADDR" *)
  output wire [33:0] M_AXI_MEM_awaddr,
  (* X_INTERFACE_INFO = "xilinx.com:interface:aximm:1.0 M_AXI_MEM AWBURST" *)
  output wire [1:0] M_AXI_MEM_awburst,
  (* X_INTERFACE_INFO = "xilinx.com:interface:aximm:1.0 M_AXI_MEM AWCACHE" *)
  output wire [3:0] M_AXI_MEM_awcache,
  (* X_INTERFACE_INFO = "xilinx.com:interface:aximm:1.0 M_AXI_MEM AWID" *)
  output wire [3:0] M_AXI_MEM_awid,
  (* X_INTERFACE_INFO = "xilinx.com:interface:aximm:1.0 M_AXI_MEM AWLEN" *)
  output wire [7:0] M_AXI_MEM_awlen,
  (* X_INTERFACE_INFO = "xilinx.com:interface:aximm:1.0 M_AXI_MEM AWSIZE" *)
  output wire [2:0] M_AXI_MEM_awsize,
  (* X_INTERFACE_INFO = "xilinx.com:interface:aximm:1.0 M_AXI_MEM AWLOCK" *)
  output wire M_AXI_MEM_awlock,
  (* X_INTERFACE_INFO = "xilinx.com:interface:aximm:1.0 M_AXI_MEM AWPROT" *)
  output wire [2:0] M_AXI_MEM_awprot,
  (* X_INTERFACE_INFO = "xilinx.com:interface:aximm:1.0 M_AXI_MEM AWQOS" *)
  output wire [3:0] M_AXI_MEM_awqos,
  (* X_INTERFACE_INFO = "xilinx.com:interface:aximm:1.0 M_AXI_MEM AWVALID" *)
  output wire M_AXI_MEM_awvalid,
  (* X_INTERFACE_INFO = "xilinx.com:interface:aximm:1.0 M_AXI_MEM AWREADY" *)
  input wire M_AXI_MEM_awready,
  (* X_INTERFACE_INFO = "xilinx.com:interface:aximm:1.0 M_AXI_MEM WDATA" *)
  output wire [255:0] M_AXI_MEM_wdata,
  (* X_INTERFACE_INFO = "xilinx.com:interface:aximm:1.0 M_AXI_MEM WSTRB" *)
  output wire [31:0] M_AXI_MEM_wstrb,
  (* X_INTERFACE_INFO = "xilinx.com:interface:aximm:1.0 M_AXI_MEM WLAST" *)
  output wire M_AXI_MEM_wlast,
  (* X_INTERFACE_INFO = "xilinx.com:interface:aximm:1.0 M_AXI_MEM WVALID" *)
  output wire M_AXI_MEM_wvalid,
  (* X_INTERFACE_INFO = "xilinx.com:interface:aximm:1.0 M_AXI_MEM WREADY" *)
  input wire M_AXI_MEM_wready,
  (* X_INTERFACE_INFO = "xilinx.com:interface:aximm:1.0 M_AXI_MEM BID" *)
  input wire [3:0] M_AXI_MEM_bid,
  (* X_INTERFACE_INFO = "xilinx.com:interface:aximm:1.0 M_AXI_MEM BRESP" *)
  input wire [1:0] M_AXI_MEM_bresp,
  (* X_INTERFACE_INFO = "xilinx.com:interface:aximm:1.0 M_AXI_MEM BVALID" *)
  input wire M_AXI_MEM_bvalid,
  (* X_INTERFACE_INFO = "xilinx.com:interface:aximm:1.0 M_AXI_MEM BREADY" *)
  output wire M_AXI_MEM_bready,
  (* X_INTERFACE_INFO = "xilinx.com:interface:aximm:1.0 M_AXI_MEM ARADDR" *)
  output wire [33:0] M_AXI_MEM_araddr,
  (* X_INTERFACE_INFO = "xilinx.com:interface:aximm:1.0 M_AXI_MEM ARBURST" *)
  output wire [1:0] M_AXI_MEM_arburst,
  (* X_INTERFACE_INFO = "xilinx.com:interface:aximm:1.0 M_AXI_MEM ARCACHE" *)
  output wire [3:0] M_AXI_MEM_arcache,
  (* X_INTERFACE_INFO = "xilinx.com:interface:aximm:1.0 M_AXI_MEM ARID" *)
  output wire [3:0] M_AXI_MEM_arid,
  (* X_INTERFACE_INFO = "xilinx.com:interface:aximm:1.0 M_AXI_MEM ARLEN" *)
  output wire [7:0] M_AXI_MEM_arlen,
  (* X_INTERFACE_INFO = "xilinx.com:interface:aximm:1.0 M_AXI_MEM ARSIZE" *)
  output wire [2:0] M_AXI_MEM_arsize,
  (* X_INTERFACE_INFO = "xilinx.com:interface:aximm:1.0 M_AXI_MEM ARLOCK" *)
  output wire M_AXI_MEM_arlock,
  (* X_INTERFACE_INFO = "xilinx.com:interface:aximm:1.0 M_AXI_MEM ARPROT" *)
  output wire [2:0] M_AXI_MEM_arprot,
  (* X_INTERFACE_INFO = "xilinx.com:interface:aximm:1.0 M_AXI_MEM ARQOS" *)
  output wire [3:0] M_AXI_MEM_arqos,
  (* X_INTERFACE_INFO = "xilinx.com:interface:aximm:1.0 M_AXI_MEM ARVALID" *)
  output wire M_AXI_MEM_arvalid,
  (* X_INTERFACE_INFO = "xilinx.com:interface:aximm:1.0 M_AXI_MEM ARREADY" *)
  input wire M_AXI_MEM_arready,
  (* X_INTERFACE_INFO = "xilinx.com:interface:aximm:1.0 M_AXI_MEM RDATA" *)
  input wire [255:0] M_AXI_MEM_rdata,
  (* X_INTERFACE_INFO = "xilinx.com:interface:aximm:1.0 M_AXI_MEM RID" *)
  input wire [3:0] M_AXI_MEM_rid,
  (* X_INTERFACE_INFO = "xilinx.com:interface:aximm:1.0 M_AXI_MEM RLAST" *)
  input wire M_AXI_MEM_rlast,
  (* X_INTERFACE_INFO = "xilinx.com:interface:aximm:1.0 M_AXI_MEM RRESP" *)
  input wire [1:0] M_AXI_MEM_rresp,
  (* X_INTERFACE_INFO = "xilinx.com:interface:aximm:1.0 M_AXI_MEM RVALID" *)
  input wire M_AXI_MEM_rvalid,
  (* X_INTERFACE_INFO = "xilinx.com:interface:aximm:1.0 M_AXI_MEM RREADY" *)
  output wire M_AXI_MEM_rready
);

  wire [33:0] mem_awaddr;
  wire [33:0] mem_araddr;
  wire clock_enable;
  wire [63:0] unused_exit;
  wire [63:0] unused_step;
  wire unused_uart_out_valid;
  wire unused_uart_in_valid;
  wire [7:0] unused_uart_out_ch;
  wire perf_mode;

  U280PerfMailbox perf_mailbox (
    .ref_clk(ref_clk),
    .ref_reset(ref_reset),
    .cpu_clk(cpu_clk),
    .cpu_reset(reset),
    .perf_request(perf_control[2]),
    .diff_clock_enable(clock_enable),
    .read_index(perf_control[31:16]),
    .uart_valid(unused_uart_out_valid),
    .uart_char(unused_uart_out_ch),
    .perf_mode(perf_mode),
    .read_data(perf_read_data)
  );

  BUFGCE #(
    .CE_TYPE("SYNC")
  ) cpu_clock_gate (
    .I(ref_clk),
    .CE(clock_enable | perf_mode),
    .O(cpu_clk)
  );

  // Translate the SoC's 0x80000000 PMEM base to DDR byte offset zero.
  localparam [33:0] SOC_DDR_BASE = 34'h80000000;
  assign M_AXI_MEM_awaddr = mem_awaddr - SOC_DDR_BASE;
  assign M_AXI_MEM_araddr = mem_araddr - SOC_DDR_BASE;
  assign M_AXIS_DIFF_tkeep = {64{1'b1}};

  assign u280Debug_lsu_ctrl = {
    u280Debug_backend_load_stageValid,
    u280Debug_backend_load_stageReady,
    u280Debug_backend_load_status,
    u280Debug_backend_load_replayCause
  };
  assign u280Debug_lsu_vaddr = {
    u280Debug_backend_load_stageVaddr_3,
    u280Debug_backend_load_stageVaddr_2,
    u280Debug_backend_load_stageVaddr_1,
    u280Debug_backend_load_stageVaddr_0
  };
  assign u280Debug_lsu_paddr = {
    u280Debug_backend_load_stagePaddr_3,
    u280Debug_backend_load_stagePaddr_2,
    u280Debug_backend_load_stagePaddr_1,
    u280Debug_backend_load_stagePaddr_0
  };
  assign u280Debug_mgu_ctrl = {
    u280Debug_backend_mgu_reqValid,
    u280Debug_backend_mgu_reqReady,
    u280Debug_backend_mgu_mulStageValid,
    u280Debug_backend_mgu_divReqReady,
    u280Debug_backend_mgu_divRespValid,
    u280Debug_backend_mgu_writebackValid
  };
  assign u280Debug_ddr_ar_ctrl = {
    M_AXI_MEM_arvalid, M_AXI_MEM_arready, M_AXI_MEM_arid, M_AXI_MEM_arlen
  };
  assign u280Debug_ddr_r_ctrl = {
    M_AXI_MEM_rvalid, M_AXI_MEM_rready, M_AXI_MEM_rid, M_AXI_MEM_rlast,
    M_AXI_MEM_rresp
  };
  assign u280Debug_ddr_aw_ctrl = {
    M_AXI_MEM_awvalid, M_AXI_MEM_awready, M_AXI_MEM_awid, M_AXI_MEM_awlen
  };
  assign u280Debug_ddr_w_ctrl = {
    M_AXI_MEM_wvalid, M_AXI_MEM_wready, M_AXI_MEM_wlast, M_AXI_MEM_wstrb
  };
  assign u280Debug_ddr_b_ctrl = {
    M_AXI_MEM_bvalid, M_AXI_MEM_bready, M_AXI_MEM_bid, M_AXI_MEM_bresp
  };
  assign u280Debug_ddr_araddr = M_AXI_MEM_araddr;
  assign u280Debug_ddr_rdata = M_AXI_MEM_rdata;
  assign u280Debug_ddr_awaddr = M_AXI_MEM_awaddr;
  assign u280Debug_ddr_wdata = M_AXI_MEM_wdata;

  SimTop sim (
    .clock(cpu_clk),
    .reset(reset),
    .difftest_exit(unused_exit),
    .difftest_step(unused_step),
    .difftest_perfCtrl_clean(1'b0),
    .difftest_perfCtrl_dump(1'b0),
    .difftest_logCtrl_begin(64'b0),
    .difftest_logCtrl_end(64'b0),
    .difftest_logCtrl_level(64'b0),
    .difftest_uart_out_valid(unused_uart_out_valid),
    .difftest_uart_out_ch(unused_uart_out_ch),
    .difftest_uart_in_valid(unused_uart_in_valid),
    .difftest_uart_in_ch(8'b0),
    .difftest_ref_clock(ref_clk),
    .difftest_to_host_axis_ready(M_AXIS_DIFF_tready),
    .difftest_to_host_axis_valid(M_AXIS_DIFF_tvalid),
    .difftest_to_host_axis_bits_data(M_AXIS_DIFF_tdata),
    .difftest_to_host_axis_bits_last(M_AXIS_DIFF_tlast),
    .difftest_clock_enable(clock_enable),
    .u280Debug_stallTrigger(u280Debug_stallTrigger),
    .u280Debug_noCommitCycles(u280Debug_noCommitCycles),
    .u280Debug_lastCommitPc(u280Debug_lastCommitPc),
    .u280Debug_backend_commitValid(u280Debug_backend_commitValid),
    .u280Debug_backend_commitPc(u280Debug_backend_commitPc),
    .u280Debug_backend_load_stageValid(u280Debug_backend_load_stageValid),
    .u280Debug_backend_load_stageReady(u280Debug_backend_load_stageReady),
    .u280Debug_backend_load_stageVaddr_0(u280Debug_backend_load_stageVaddr_0),
    .u280Debug_backend_load_stageVaddr_1(u280Debug_backend_load_stageVaddr_1),
    .u280Debug_backend_load_stageVaddr_2(u280Debug_backend_load_stageVaddr_2),
    .u280Debug_backend_load_stageVaddr_3(u280Debug_backend_load_stageVaddr_3),
    .u280Debug_backend_load_stagePaddr_0(u280Debug_backend_load_stagePaddr_0),
    .u280Debug_backend_load_stagePaddr_1(u280Debug_backend_load_stagePaddr_1),
    .u280Debug_backend_load_stagePaddr_2(u280Debug_backend_load_stagePaddr_2),
    .u280Debug_backend_load_stagePaddr_3(u280Debug_backend_load_stagePaddr_3),
    .u280Debug_backend_load_status(u280Debug_backend_load_status),
    .u280Debug_backend_load_replayCause(u280Debug_backend_load_replayCause),
    .u280Debug_backend_mgu_reqValid(u280Debug_backend_mgu_reqValid),
    .u280Debug_backend_mgu_reqReady(u280Debug_backend_mgu_reqReady),
    .u280Debug_backend_mgu_reqPc(u280Debug_backend_mgu_reqPc),
    .u280Debug_backend_mgu_mulStageValid(u280Debug_backend_mgu_mulStageValid),
    .u280Debug_backend_mgu_divReqReady(u280Debug_backend_mgu_divReqReady),
    .u280Debug_backend_mgu_divRespValid(u280Debug_backend_mgu_divRespValid),
    .u280Debug_backend_mgu_writebackValid(u280Debug_backend_mgu_writebackValid),
    .u280Debug_backend_mgu_writebackPc(u280Debug_backend_mgu_writebackPc),
    .u280Debug_backend_issue_divCandidateValid(u280Debug_backend_issue_divCandidateValid),
    .u280Debug_backend_issue_divCandidateIndex(u280Debug_backend_issue_divCandidateIndex),
    .u280Debug_backend_issue_divCandidatePc(u280Debug_backend_issue_divCandidatePc),
    .u280Debug_backend_issue_divCandidateRobPtr(u280Debug_backend_issue_divCandidateRobPtr),
    .u280Debug_backend_issue_divCandidatePsrc1(u280Debug_backend_issue_divCandidatePsrc1),
    .u280Debug_backend_issue_divCandidatePsrc2(u280Debug_backend_issue_divCandidatePsrc2),
    .u280Debug_backend_issue_divCandidateFuMask(u280Debug_backend_issue_divCandidateFuMask),
    .u280Debug_backend_issue_divCandidateSourceReady(u280Debug_backend_issue_divCandidateSourceReady),
    .u280Debug_backend_issue_divCandidateWakeup(u280Debug_backend_issue_divCandidateWakeup),
    .u280Debug_backend_issue_divCandidateIssueReady(u280Debug_backend_issue_divCandidateIssueReady),
    .u280Debug_backend_issue_divCandidatePortMatch(u280Debug_backend_issue_divCandidatePortMatch),
    .u280Debug_backend_issue_divCandidatePortEligible(u280Debug_backend_issue_divCandidatePortEligible),
    .u280Debug_backend_issue_divCandidatePortMask(u280Debug_backend_issue_divCandidatePortMask),
    .u280Debug_backend_issue_portValid(u280Debug_backend_issue_portValid),
    .u280Debug_backend_issue_portReady(u280Debug_backend_issue_portReady),
    .u280Debug_backend_robHead_ptr(u280Debug_backend_robHead_ptr),
    .u280Debug_backend_robHead_pc(u280Debug_backend_robHead_pc),
    .u280Debug_backend_robHead_inst(u280Debug_backend_robHead_inst),
    .u280Debug_backend_robHead_flags(u280Debug_backend_robHead_flags),
    .u280Debug_backend_robHead_stqPtr(u280Debug_backend_robHead_stqPtr),
    .u280Debug_backend_store_unit_0_control(u280Debug_backend_store_unit_0_control),
    .u280Debug_backend_store_unit_0_stagePc_0(u280Debug_backend_store_unit_0_stagePc_0),
    .u280Debug_backend_store_unit_0_stagePc_1(u280Debug_backend_store_unit_0_stagePc_1),
    .u280Debug_backend_store_unit_0_stagePc_2(u280Debug_backend_store_unit_0_stagePc_2),
    .u280Debug_backend_store_unit_0_stagePc_3(u280Debug_backend_store_unit_0_stagePc_3),
    .u280Debug_backend_store_unit_0_stageVaddr_0(u280Debug_backend_store_unit_0_stageVaddr_0),
    .u280Debug_backend_store_unit_0_stageVaddr_1(u280Debug_backend_store_unit_0_stageVaddr_1),
    .u280Debug_backend_store_unit_0_stageVaddr_2(u280Debug_backend_store_unit_0_stageVaddr_2),
    .u280Debug_backend_store_unit_0_stagePaddr(u280Debug_backend_store_unit_0_stagePaddr),
    .u280Debug_backend_store_unit_0_stageRobPtr_0(u280Debug_backend_store_unit_0_stageRobPtr_0),
    .u280Debug_backend_store_unit_0_stageRobPtr_1(u280Debug_backend_store_unit_0_stageRobPtr_1),
    .u280Debug_backend_store_unit_0_stageRobPtr_2(u280Debug_backend_store_unit_0_stageRobPtr_2),
    .u280Debug_backend_store_unit_0_stageRobPtr_3(u280Debug_backend_store_unit_0_stageRobPtr_3),
    .u280Debug_backend_store_unit_0_stageStqPtr_0(u280Debug_backend_store_unit_0_stageStqPtr_0),
    .u280Debug_backend_store_unit_0_stageStqPtr_1(u280Debug_backend_store_unit_0_stageStqPtr_1),
    .u280Debug_backend_store_unit_0_stageStqPtr_2(u280Debug_backend_store_unit_0_stageStqPtr_2),
    .u280Debug_backend_store_unit_0_stageStqPtr_3(u280Debug_backend_store_unit_0_stageStqPtr_3),
    .u280Debug_backend_store_queue_valid(u280Debug_backend_store_queue_valid),
    .u280Debug_backend_store_queue_committed(u280Debug_backend_store_queue_committed),
    .u280Debug_backend_store_queue_vaddrValid(u280Debug_backend_store_queue_vaddrValid),
    .u280Debug_backend_store_queue_paddrValid(u280Debug_backend_store_queue_paddrValid),
    .u280Debug_backend_store_queue_dataValid(u280Debug_backend_store_queue_dataValid),
    .u280Debug_backend_store_queue_allocPtr(u280Debug_backend_store_queue_allocPtr),
    .u280Debug_backend_store_queue_drainPtr(u280Debug_backend_store_queue_drainPtr),
    .u280Debug_backend_store_queue_control(u280Debug_backend_store_queue_control),
    .u280Debug_backend_store_queue_headPc(u280Debug_backend_store_queue_headPc),
    .u280Debug_backend_store_queue_headRobPtr(u280Debug_backend_store_queue_headRobPtr),
    .u280Debug_backend_store_queue_headStqPtr(u280Debug_backend_store_queue_headStqPtr),
    .u280Debug_backend_store_queue_headVaddr(u280Debug_backend_store_queue_headVaddr),
    .u280Debug_backend_store_queue_headPaddr(u280Debug_backend_store_queue_headPaddr),
    .u280Debug_backend_store_queue_headData(u280Debug_backend_store_queue_headData),
    .u280Debug_backend_store_queue_headMask(u280Debug_backend_store_queue_headMask),
    .u280Debug_backend_store_queue_dgenValid(u280Debug_backend_store_queue_dgenValid),
    .u280Debug_backend_store_queue_dgenReady(u280Debug_backend_store_queue_dgenReady),
    .u280Debug_backend_store_queue_dgenIndex(u280Debug_backend_store_queue_dgenIndex),
    .u280Debug_backend_store_queue_dgenData(u280Debug_backend_store_queue_dgenData),
    .u280Debug_backend_store_sbuffer_state(u280Debug_backend_store_sbuffer_state),
    .u280Debug_backend_store_sbuffer_entryValid(u280Debug_backend_store_sbuffer_entryValid),
    .u280Debug_backend_store_sbuffer_entryInflight(u280Debug_backend_store_sbuffer_entryInflight),
    .u280Debug_backend_store_sbuffer_entrySameBlock(u280Debug_backend_store_sbuffer_entrySameBlock),
    .u280Debug_backend_store_sbuffer_control(u280Debug_backend_store_sbuffer_control),
    .u280Debug_backend_store_sbuffer_enqPaddr(u280Debug_backend_store_sbuffer_enqPaddr),
    .u280Debug_backend_store_sbuffer_enqData(u280Debug_backend_store_sbuffer_enqData),
    .u280Debug_backend_store_sbuffer_enqMask(u280Debug_backend_store_sbuffer_enqMask),
    .u280Debug_backend_store_sbuffer_dcachePaddr(u280Debug_backend_store_sbuffer_dcachePaddr),
    .u280Debug_backend_store_sbuffer_dcacheId(u280Debug_backend_store_sbuffer_dcacheId),
    .u280Debug_backend_store_sbuffer_responseId(u280Debug_backend_store_sbuffer_responseId),
    .mem_axi4_0_aw_ready(M_AXI_MEM_awready),
    .mem_axi4_0_aw_valid(M_AXI_MEM_awvalid),
    .mem_axi4_0_aw_bits_id(M_AXI_MEM_awid),
    .mem_axi4_0_aw_bits_addr(mem_awaddr),
    .mem_axi4_0_aw_bits_len(M_AXI_MEM_awlen),
    .mem_axi4_0_aw_bits_size(M_AXI_MEM_awsize),
    .mem_axi4_0_aw_bits_burst(M_AXI_MEM_awburst),
    .mem_axi4_0_aw_bits_lock(M_AXI_MEM_awlock),
    .mem_axi4_0_aw_bits_cache(M_AXI_MEM_awcache),
    .mem_axi4_0_aw_bits_prot(M_AXI_MEM_awprot),
    .mem_axi4_0_aw_bits_qos(M_AXI_MEM_awqos),
    .mem_axi4_0_w_ready(M_AXI_MEM_wready),
    .mem_axi4_0_w_valid(M_AXI_MEM_wvalid),
    .mem_axi4_0_w_bits_data(M_AXI_MEM_wdata),
    .mem_axi4_0_w_bits_strb(M_AXI_MEM_wstrb),
    .mem_axi4_0_w_bits_last(M_AXI_MEM_wlast),
    .mem_axi4_0_b_ready(M_AXI_MEM_bready),
    .mem_axi4_0_b_valid(M_AXI_MEM_bvalid),
    .mem_axi4_0_b_bits_id(M_AXI_MEM_bid),
    .mem_axi4_0_b_bits_resp(M_AXI_MEM_bresp),
    .mem_axi4_0_ar_ready(M_AXI_MEM_arready),
    .mem_axi4_0_ar_valid(M_AXI_MEM_arvalid),
    .mem_axi4_0_ar_bits_id(M_AXI_MEM_arid),
    .mem_axi4_0_ar_bits_addr(mem_araddr),
    .mem_axi4_0_ar_bits_len(M_AXI_MEM_arlen),
    .mem_axi4_0_ar_bits_size(M_AXI_MEM_arsize),
    .mem_axi4_0_ar_bits_burst(M_AXI_MEM_arburst),
    .mem_axi4_0_ar_bits_lock(M_AXI_MEM_arlock),
    .mem_axi4_0_ar_bits_cache(M_AXI_MEM_arcache),
    .mem_axi4_0_ar_bits_prot(M_AXI_MEM_arprot),
    .mem_axi4_0_ar_bits_qos(M_AXI_MEM_arqos),
    .mem_axi4_0_r_ready(M_AXI_MEM_rready),
    .mem_axi4_0_r_valid(M_AXI_MEM_rvalid),
    .mem_axi4_0_r_bits_id(M_AXI_MEM_rid),
    .mem_axi4_0_r_bits_data(M_AXI_MEM_rdata),
    .mem_axi4_0_r_bits_resp(M_AXI_MEM_rresp),
    .mem_axi4_0_r_bits_last(M_AXI_MEM_rlast)
  );
endmodule
