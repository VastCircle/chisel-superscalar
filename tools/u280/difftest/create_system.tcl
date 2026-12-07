set script_dir [file dirname [file normalize [info script]]]
set repo_dir [file normalize [file join $script_dir ../../..]]
set build_dir [file join $repo_dir build u280-difftest]
if {[info exists ::env(U280_DIFFTEST_BUILD_DIR)]} {
  set build_dir [file normalize $::env(U280_DIFFTEST_BUILD_DIR)]
}
set project_dir [file join $build_dir vivado]
set rtl_dir [file join $build_dir rtl]

if {![file isfile [file join $rtl_dir SimTop.sv]]} {
  error "Missing generated DiffTest RTL under $rtl_dir"
}

source [file join $repo_dir generators/chipyard/sims/firesim/platforms/xilinx_alveo_u280/cl_firesim/scripts/au280_2021.1.tcl]
create_project -force u280_difftest $project_dir -part $part
set_property board_part $board_part [current_project]
set_property target_language Verilog [current_project]

read_verilog -sv [file join $rtl_dir SimTop.sv]
read_verilog -sv [file join $script_dir U280PerfMailbox.sv]
set soc_rtl [file join $script_dir U280DiffSoc.sv]
read_verilog $soc_rtl
set_property file_type Verilog [get_files $soc_rtl]
read_verilog [file join $repo_dir generators/chipyard/sims/firesim/platforms/xilinx_alveo_u250/cl_firesim/design/axi_tieoff_master.v]
update_compile_order -fileset sources_1

create_bd_design u280_difftest
current_bd_design u280_difftest

set ddr4_port [create_bd_intf_port -mode Master -vlnv xilinx.com:interface:ddr4_rtl:1.0 ddr4_sdram_c0]
set sysclk_port [create_bd_intf_port -mode Slave -vlnv xilinx.com:interface:diff_clock_rtl:1.0 sysclk0]
set_property CONFIG.FREQ_HZ 100000000 $sysclk_port
set pcie_port [create_bd_intf_port -mode Master -vlnv xilinx.com:interface:pcie_7x_mgt_rtl:1.0 pci_express_x16]
set pcie_refclk_port [create_bd_intf_port -mode Slave -vlnv xilinx.com:interface:diff_clock_rtl:1.0 pcie_refclk]
set_property CONFIG.FREQ_HZ 100000000 $pcie_refclk_port

set pcie_perstn [create_bd_port -dir I -type rst pcie_perstn]
set_property CONFIG.POLARITY ACTIVE_LOW $pcie_perstn
set resetn [create_bd_port -dir I -type rst resetn]
set_property CONFIG.POLARITY ACTIVE_LOW $resetn

set ddr4 [create_bd_cell -type ip -vlnv xilinx.com:ip:ddr4:2.2 ddr4_0]
set_property -dict [list \
  CONFIG.C0.DDR4_AUTO_AP_COL_A3 {true} \
  CONFIG.C0.DDR4_InputClockPeriod {9996} \
  CONFIG.C0.DDR4_MCS_ECC {false} \
  CONFIG.C0_CLOCK_BOARD_INTERFACE {sysclk0} \
  CONFIG.C0_DDR4_BOARD_INTERFACE {ddr4_sdram_c0} \
  CONFIG.Debug_Signal {Disable} \
  CONFIG.RESET_BOARD_INTERFACE {resetn} \
] $ddr4

set clk_wiz [create_bd_cell -type ip -vlnv xilinx.com:ip:clk_wiz:6.0 clk_wiz_0]
set_property -dict [list \
  CONFIG.CLKOUT1_REQUESTED_OUT_FREQ {50.000} \
  CONFIG.USE_LOCKED {false} \
] $clk_wiz

set xdma [create_bd_cell -type ip -vlnv xilinx.com:ip:xdma:4.1 xdma_0]
set_property -dict [list \
  CONFIG.PCIE_BOARD_INTERFACE {pci_express_x16} \
  CONFIG.SYS_RST_N_BOARD_INTERFACE {pcie_perstn} \
  CONFIG.functional_mode {DMA} \
  CONFIG.xdma_axi_intf_mm {AXI_Stream} \
  CONFIG.xdma_rnum_chnl {1} \
  CONFIG.xdma_wnum_chnl {1} \
  CONFIG.axi_data_width {512_bit} \
  CONFIG.axilite_master_en {true} \
  CONFIG.axilite_master_size {32} \
  CONFIG.axilite_master_scale {Kilobytes} \
  CONFIG.pf0_bar0_size {128} \
  CONFIG.pf0_bar0_scale {Kilobytes} \
  CONFIG.axil_master_64bit_en {true} \
  CONFIG.axist_bypass_en {true} \
  CONFIG.pf0_bar0_64bit {true} \
  CONFIG.pf0_bar2_enabled {true} \
  CONFIG.pf0_bar2_size {1} \
  CONFIG.pf0_bar2_scale {Megabytes} \
  CONFIG.axist_bypass_size {1} \
  CONFIG.axist_bypass_scale {Megabytes} \
  CONFIG.pciebar2axibar_axist_bypass {0x0000000000000000} \
] $xdma

set xdma_bar2_enabled [get_property CONFIG.pf0_bar2_enabled $xdma]
if {$xdma_bar2_enabled ne "true"} {
  error "XDMA PF0 BAR2 bypass is disabled (CONFIG.pf0_bar2_enabled=$xdma_bar2_enabled)"
}
puts "XDMA BAR0 64-bit=[get_property CONFIG.pf0_bar0_64bit $xdma], bypass aperture=[get_property CONFIG.axist_bypass_size $xdma] [get_property CONFIG.axist_bypass_scale $xdma]"

set soc [create_bd_cell -type module -reference U280DiffSoc u280_diff_soc_0]
set ila [create_bd_cell -type ip -vlnv xilinx.com:ip:ila:6.2 u280_stall_ila]
set_property -dict [list \
  CONFIG.C_MONITOR_TYPE {Native} \
  CONFIG.C_DATA_DEPTH {2048} \
  CONFIG.C_NUM_OF_PROBES {19} \
  CONFIG.C_TRIGIN_EN {true} \
  CONFIG.C_ENABLE_ILA_AXI_MON {false} \
  CONFIG.C_PROBE0_WIDTH {32} \
  CONFIG.C_PROBE1_WIDTH {64} \
  CONFIG.C_PROBE2_WIDTH {64} \
  CONFIG.C_PROBE3_WIDTH {1} \
  CONFIG.C_PROBE4_WIDTH {64} \
  CONFIG.C_PROBE5_WIDTH {8} \
  CONFIG.C_PROBE6_WIDTH {28} \
  CONFIG.C_PROBE7_WIDTH {256} \
  CONFIG.C_PROBE8_WIDTH {256} \
  CONFIG.C_PROBE9_WIDTH {64} \
  CONFIG.C_PROBE10_WIDTH {34} \
  CONFIG.C_PROBE11_WIDTH {14} \
  CONFIG.C_PROBE12_WIDTH {256} \
  CONFIG.C_PROBE13_WIDTH {9} \
  CONFIG.C_PROBE14_WIDTH {34} \
  CONFIG.C_PROBE15_WIDTH {14} \
  CONFIG.C_PROBE16_WIDTH {256} \
  CONFIG.C_PROBE17_WIDTH {35} \
  CONFIG.C_PROBE18_WIDTH {8} \
] $ila

# Keep the existing whole-system stall ILA and add a second, focused probe
# set across ROB -> StoreUnit -> StoreQueue -> SBuffer. Probe widths are read
# from the generated SoC module-reference pins so the BD fails early if the
# debug bundle and this connection list get out of sync.
set store_probe_ports [list \
  u280Debug_no_commit_cycles \
  u280Debug_backend_rob_head_pc \
  u280Debug_backend_rob_head_inst \
  u280Debug_backend_rob_head_flags \
  u280Debug_backend_rob_head_ptr \
  u280Debug_backend_rob_head_stq_ptr \
  u280Debug_backend_store_unit_0_control \
  u280Debug_backend_store_unit_0_stage_pc_0 \
  u280Debug_backend_store_unit_0_stage_pc_1 \
  u280Debug_backend_store_unit_0_stage_pc_2 \
  u280Debug_backend_store_unit_0_stage_pc_3 \
  u280Debug_backend_store_unit_0_stage_vaddr_0 \
  u280Debug_backend_store_unit_0_stage_vaddr_1 \
  u280Debug_backend_store_unit_0_stage_vaddr_2 \
  u280Debug_backend_store_unit_0_stage_paddr \
  u280Debug_backend_store_unit_0_stage_rob_ptr_0 \
  u280Debug_backend_store_unit_0_stage_rob_ptr_1 \
  u280Debug_backend_store_unit_0_stage_rob_ptr_2 \
  u280Debug_backend_store_unit_0_stage_rob_ptr_3 \
  u280Debug_backend_store_unit_0_stage_stq_ptr_0 \
  u280Debug_backend_store_unit_0_stage_stq_ptr_1 \
  u280Debug_backend_store_unit_0_stage_stq_ptr_2 \
  u280Debug_backend_store_unit_0_stage_stq_ptr_3 \
  u280Debug_backend_store_queue_valid \
  u280Debug_backend_store_queue_committed \
  u280Debug_backend_store_queue_vaddr_valid \
  u280Debug_backend_store_queue_paddr_valid \
  u280Debug_backend_store_queue_data_valid \
  u280Debug_backend_store_queue_alloc_ptr \
  u280Debug_backend_store_queue_drain_ptr \
  u280Debug_backend_store_queue_control \
  u280Debug_backend_store_queue_head_pc \
  u280Debug_backend_store_queue_head_rob_ptr \
  u280Debug_backend_store_queue_head_stq_ptr \
  u280Debug_backend_store_queue_head_vaddr \
  u280Debug_backend_store_queue_head_paddr \
  u280Debug_backend_store_queue_head_data \
  u280Debug_backend_store_queue_head_mask \
  u280Debug_backend_store_queue_dgen_valid \
  u280Debug_backend_store_queue_dgen_ready \
  u280Debug_backend_store_queue_dgen_index \
  u280Debug_backend_store_queue_dgen_data \
  u280Debug_backend_store_sbuffer_state \
  u280Debug_backend_store_sbuffer_entry_valid \
  u280Debug_backend_store_sbuffer_entry_inflight \
  u280Debug_backend_store_sbuffer_entry_same_block \
  u280Debug_backend_store_sbuffer_control \
  u280Debug_backend_store_sbuffer_enq_paddr \
  u280Debug_backend_store_sbuffer_enq_data \
  u280Debug_backend_store_sbuffer_enq_mask \
  u280Debug_backend_store_sbuffer_dcache_paddr \
  u280Debug_backend_store_sbuffer_dcache_id \
  u280Debug_backend_store_sbuffer_response_id]

proc bd_pin_width {pin_name} {
  set pin [get_bd_pins -quiet $pin_name]
  if {[llength $pin] != 1} {
    error "Expected one U280 store debug pin $pin_name, found [llength $pin]"
  }
  set left [get_property LEFT $pin]
  set right [get_property RIGHT $pin]
  if {$left eq "" || $right eq ""} { return 1 }
  return [expr {abs($left - $right) + 1}]
}

set store_ila [create_bd_cell -type ip -vlnv xilinx.com:ip:ila:6.2 u280_store_ila]
set store_ila_properties [list \
  CONFIG.C_MONITOR_TYPE {Native} \
  CONFIG.C_DATA_DEPTH {2048} \
  CONFIG.C_NUM_OF_PROBES [llength $store_probe_ports] \
  CONFIG.C_TRIGIN_EN {true} \
  CONFIG.C_ENABLE_ILA_AXI_MON {false}]
set store_probe_map [open [file join $build_dir store-ila-probes.tsv] w]
for {set probe_index 0} {$probe_index < [llength $store_probe_ports]} {incr probe_index} {
  set probe_port [lindex $store_probe_ports $probe_index]
  set probe_width [bd_pin_width "u280_diff_soc_0/$probe_port"]
  lappend store_ila_properties CONFIG.C_PROBE${probe_index}_WIDTH $probe_width
  puts $store_probe_map "$probe_index\t$probe_port\t$probe_width"
}
close $store_probe_map
set_property -dict $store_ila_properties $store_ila

set issue_probe_ports [list \
  u280Debug_no_commit_cycles \
  u280Debug_last_commit_pc \
  u280Debug_backend_rob_head_pc \
  u280Debug_backend_rob_head_inst \
  u280Debug_backend_rob_head_flags \
  u280Debug_backend_issue_div_candidate_valid \
  u280Debug_backend_issue_div_candidate_index \
  u280Debug_backend_issue_div_candidate_pc \
  u280Debug_backend_issue_div_candidate_rob_ptr \
  u280Debug_backend_issue_div_candidate_psrc1 \
  u280Debug_backend_issue_div_candidate_psrc2 \
  u280Debug_backend_issue_div_candidate_fu_mask \
  u280Debug_backend_issue_div_candidate_source_ready \
  u280Debug_backend_issue_div_candidate_wakeup \
  u280Debug_backend_issue_div_candidate_issue_ready \
  u280Debug_backend_issue_div_candidate_port_match \
  u280Debug_backend_issue_div_candidate_port_eligible \
  u280Debug_backend_issue_div_candidate_port_mask \
  u280Debug_backend_issue_port_valid \
  u280Debug_backend_issue_port_ready \
  u280Debug_backend_mgu_req_valid \
  u280Debug_backend_mgu_req_ready \
  u280Debug_backend_mgu_req_pc \
  u280Debug_backend_mgu_div_req_ready \
  u280Debug_backend_mgu_div_resp_valid \
  u280Debug_backend_mgu_writeback_valid \
  u280Debug_backend_mgu_writeback_pc]

set issue_ila [create_bd_cell -type ip -vlnv xilinx.com:ip:ila:6.2 u280_issue_ila]
set issue_ila_properties [list \
  CONFIG.C_MONITOR_TYPE {Native} \
  CONFIG.C_DATA_DEPTH {2048} \
  CONFIG.C_NUM_OF_PROBES [llength $issue_probe_ports] \
  CONFIG.C_TRIGIN_EN {true} \
  CONFIG.C_ENABLE_ILA_AXI_MON {false}]
set issue_probe_map [open [file join $build_dir issue-ila-probes.tsv] w]
for {set probe_index 0} {$probe_index < [llength $issue_probe_ports]} {incr probe_index} {
  set probe_port [lindex $issue_probe_ports $probe_index]
  set probe_width [bd_pin_width "u280_diff_soc_0/$probe_port"]
  lappend issue_ila_properties CONFIG.C_PROBE${probe_index}_WIDTH $probe_width
  puts $issue_probe_map "$probe_index\t$probe_port\t$probe_width"
}
close $issue_probe_map
set_property -dict $issue_ila_properties $issue_ila

set gpio [create_bd_cell -type ip -vlnv xilinx.com:ip:axi_gpio:2.0 axi_gpio_0]
set_property -dict [list \
  CONFIG.C_ALL_OUTPUTS {1} \
  CONFIG.C_DOUT_DEFAULT {0x00000003} \
  CONFIG.C_GPIO_WIDTH {32} \
  CONFIG.C_IS_DUAL {1} \
  CONFIG.C_GPIO2_WIDTH {32} \
  CONFIG.C_ALL_INPUTS_2 {1} \
] $gpio

set axi_bypass_cc [create_bd_cell -type ip -vlnv xilinx.com:ip:axi_clock_converter:2.1 axi_bypass_clock_converter]
set axi_gpio_cc [create_bd_cell -type ip -vlnv xilinx.com:ip:axi_clock_converter:2.1 axi_gpio_clock_converter]
set axi_mem_cc [create_bd_cell -type ip -vlnv xilinx.com:ip:axi_clock_converter:2.1 axi_mem_clock_converter]
set_property CONFIG.ACLK_ASYNC {1} $axi_mem_cc

set axis_c2h_cc [create_bd_cell -type ip -vlnv xilinx.com:ip:axis_clock_converter:1.1 axis_c2h_clock_converter]
set_property -dict [list \
  CONFIG.TDATA_NUM_BYTES {64} \
  CONFIG.HAS_TKEEP {1} \
  CONFIG.HAS_TLAST {1} \
] $axis_c2h_cc

set axi_smc [create_bd_cell -type ip -vlnv xilinx.com:ip:smartconnect:1.0 axi_ddr_smartconnect]
set_property -dict [list CONFIG.NUM_SI {2} CONFIG.NUM_MI {1}] $axi_smc

set axi_tieoff [create_bd_cell -type module -reference axi_tieoff_master axi_tieoff_master_0]
set reset_or [create_bd_cell -type ip -vlnv xilinx.com:ip:util_vector_logic:2.0 reset_or]
set_property -dict [list CONFIG.C_OPERATION {or} CONFIG.C_SIZE {1}] $reset_or
set cpu_resetn_inv [create_bd_cell -type ip -vlnv xilinx.com:ip:util_vector_logic:2.0 cpu_resetn_inv]
set_property -dict [list CONFIG.C_OPERATION {not} CONFIG.C_SIZE {1}] $cpu_resetn_inv
set reset_invert [create_bd_cell -type ip -vlnv xilinx.com:ip:util_vector_logic:2.0 resetn_inv]
set_property -dict [list CONFIG.C_OPERATION {not} CONFIG.C_SIZE {1}] $reset_invert
set gpio_cpu_reset_slice [create_bd_cell -type ip -vlnv xilinx.com:ip:xlslice:1.0 gpio_cpu_reset_slice]
set_property -dict [list CONFIG.DIN_WIDTH {32} CONFIG.DIN_FROM {0} CONFIG.DIN_TO {0} CONFIG.DOUT_WIDTH {1}] $gpio_cpu_reset_slice
set gpio_c2h_reset_slice [create_bd_cell -type ip -vlnv xilinx.com:ip:xlslice:1.0 gpio_c2h_reset_slice]
set_property -dict [list CONFIG.DIN_WIDTH {32} CONFIG.DIN_FROM {1} CONFIG.DIN_TO {1} CONFIG.DOUT_WIDTH {1}] $gpio_c2h_reset_slice
set c2h_resetn_inv [create_bd_cell -type ip -vlnv xilinx.com:ip:util_vector_logic:2.0 c2h_resetn_inv]
set_property -dict [list CONFIG.C_OPERATION {not} CONFIG.C_SIZE {1}] $c2h_resetn_inv
set c2h_s_resetn_and [create_bd_cell -type ip -vlnv xilinx.com:ip:util_vector_logic:2.0 c2h_s_resetn_and]
set_property -dict [list CONFIG.C_OPERATION {and} CONFIG.C_SIZE {1}] $c2h_s_resetn_and
set c2h_m_resetn_and [create_bd_cell -type ip -vlnv xilinx.com:ip:util_vector_logic:2.0 c2h_m_resetn_and]
set_property -dict [list CONFIG.C_OPERATION {and} CONFIG.C_SIZE {1}] $c2h_m_resetn_and
set irq_zero [create_bd_cell -type ip -vlnv xilinx.com:ip:xlconstant:1.1 xdma_irq_zero]
set_property -dict [list CONFIG.CONST_VAL {0} CONFIG.CONST_WIDTH {1}] $irq_zero
set pcie_refclk_buf [create_bd_cell -type ip -vlnv xilinx.com:ip:util_ds_buf:2.2 util_ds_buf]
set_property -dict [list \
  CONFIG.C_BUF_TYPE {IBUFDSGTE} \
  CONFIG.DIFF_CLK_IN_BOARD_INTERFACE {pcie_refclk} \
  CONFIG.USE_BOARD_FLOW {true} \
] $pcie_refclk_buf
set sys_reset [create_bd_cell -type ip -vlnv xilinx.com:ip:proc_sys_reset:5.0 proc_sys_reset_0]
set ddr_reset [create_bd_cell -type ip -vlnv xilinx.com:ip:proc_sys_reset:5.0 proc_sys_reset_1]
set cpu_reset [create_bd_cell -type ip -vlnv xilinx.com:ip:proc_sys_reset:5.0 proc_sys_reset_2]
set c2h_s_reset [create_bd_cell -type ip -vlnv xilinx.com:ip:proc_sys_reset:5.0 c2h_s_axis_reset]
set c2h_m_reset [create_bd_cell -type ip -vlnv xilinx.com:ip:proc_sys_reset:5.0 c2h_m_axis_reset]

connect_bd_intf_net [get_bd_intf_ports ddr4_sdram_c0] [get_bd_intf_pins ddr4_0/C0_DDR4]
connect_bd_intf_net [get_bd_intf_ports sysclk0] [get_bd_intf_pins ddr4_0/C0_SYS_CLK]
connect_bd_intf_net [get_bd_intf_ports pci_express_x16] [get_bd_intf_pins xdma_0/pcie_mgt]
connect_bd_intf_net [get_bd_intf_ports pcie_refclk] [get_bd_intf_pins util_ds_buf/CLK_IN_D]
connect_bd_intf_net [get_bd_intf_pins u280_diff_soc_0/M_AXI_MEM] [get_bd_intf_pins axi_mem_clock_converter/S_AXI]
connect_bd_intf_net [get_bd_intf_pins axi_mem_clock_converter/M_AXI] [get_bd_intf_pins axi_ddr_smartconnect/S00_AXI]
connect_bd_intf_net [get_bd_intf_pins xdma_0/M_AXI_BYPASS] [get_bd_intf_pins axi_bypass_clock_converter/S_AXI]
connect_bd_intf_net [get_bd_intf_pins axi_bypass_clock_converter/M_AXI] [get_bd_intf_pins axi_ddr_smartconnect/S01_AXI]
connect_bd_intf_net [get_bd_intf_pins axi_ddr_smartconnect/M00_AXI] [get_bd_intf_pins ddr4_0/C0_DDR4_S_AXI]
connect_bd_intf_net [get_bd_intf_pins xdma_0/M_AXI_LITE] [get_bd_intf_pins axi_gpio_clock_converter/S_AXI]
connect_bd_intf_net [get_bd_intf_pins axi_gpio_clock_converter/M_AXI] [get_bd_intf_pins axi_gpio_0/S_AXI]
connect_bd_intf_net [get_bd_intf_pins u280_diff_soc_0/M_AXIS_DIFF] [get_bd_intf_pins axis_c2h_clock_converter/S_AXIS]
connect_bd_intf_net [get_bd_intf_pins axis_c2h_clock_converter/M_AXIS] [get_bd_intf_pins xdma_0/S_AXIS_C2H_0]
connect_bd_intf_net [get_bd_intf_pins axi_tieoff_master_0/TIEOFF_M_AXI_CTRL_0] [get_bd_intf_pins ddr4_0/C0_DDR4_S_AXI_CTRL]

connect_bd_net [get_bd_pins ddr4_0/c0_ddr4_ui_clk] [get_bd_pins clk_wiz_0/clk_in1] [get_bd_pins proc_sys_reset_1/slowest_sync_clk]
connect_bd_net [get_bd_pins ddr4_0/c0_ddr4_ui_clk] [get_bd_pins axi_mem_clock_converter/m_axi_aclk] [get_bd_pins axi_bypass_clock_converter/m_axi_aclk] [get_bd_pins axi_ddr_smartconnect/aclk]
connect_bd_net [get_bd_pins clk_wiz_0/clk_out1] [get_bd_pins u280_diff_soc_0/ref_clk] [get_bd_pins axi_gpio_clock_converter/m_axi_aclk] [get_bd_pins axi_gpio_0/s_axi_aclk] [get_bd_pins axis_c2h_clock_converter/s_axis_aclk] [get_bd_pins proc_sys_reset_0/slowest_sync_clk]
connect_bd_net [get_bd_pins clk_wiz_0/clk_out1] [get_bd_pins u280_stall_ila/clk]
connect_bd_net [get_bd_pins clk_wiz_0/clk_out1] [get_bd_pins u280_store_ila/clk]
connect_bd_net [get_bd_pins clk_wiz_0/clk_out1] [get_bd_pins u280_issue_ila/clk]
connect_bd_net [get_bd_pins u280_diff_soc_0/u280Debug_stall_trigger] [get_bd_pins u280_stall_ila/trig_in]
connect_bd_net [get_bd_pins u280_diff_soc_0/u280Debug_stall_trigger] [get_bd_pins u280_store_ila/trig_in]
connect_bd_net [get_bd_pins u280_diff_soc_0/u280Debug_stall_trigger] [get_bd_pins u280_issue_ila/trig_in]
for {set probe_index 0} {$probe_index < [llength $store_probe_ports]} {incr probe_index} {
  set probe_port [lindex $store_probe_ports $probe_index]
  connect_bd_net [get_bd_pins u280_diff_soc_0/$probe_port] \
    [get_bd_pins u280_store_ila/probe$probe_index]
}
for {set probe_index 0} {$probe_index < [llength $issue_probe_ports]} {incr probe_index} {
  set probe_port [lindex $issue_probe_ports $probe_index]
  connect_bd_net [get_bd_pins u280_diff_soc_0/$probe_port] \
    [get_bd_pins u280_issue_ila/probe$probe_index]
}
connect_bd_net [get_bd_pins u280_diff_soc_0/u280Debug_no_commit_cycles] [get_bd_pins u280_stall_ila/probe0]
connect_bd_net [get_bd_pins u280_diff_soc_0/u280Debug_last_commit_pc] [get_bd_pins u280_stall_ila/probe1]
connect_bd_net [get_bd_pins u280_diff_soc_0/u280Debug_backend_commit_pc] [get_bd_pins u280_stall_ila/probe2]
connect_bd_net [get_bd_pins u280_diff_soc_0/u280Debug_backend_commit_valid] [get_bd_pins u280_stall_ila/probe3]
connect_bd_net [get_bd_pins u280_diff_soc_0/u280Debug_backend_mgu_req_pc] [get_bd_pins u280_stall_ila/probe4]
connect_bd_net [get_bd_pins u280_diff_soc_0/u280Debug_mgu_ctrl] [get_bd_pins u280_stall_ila/probe5]
connect_bd_net [get_bd_pins u280_diff_soc_0/u280Debug_lsu_ctrl] [get_bd_pins u280_stall_ila/probe6]
connect_bd_net [get_bd_pins u280_diff_soc_0/u280Debug_lsu_vaddr] [get_bd_pins u280_stall_ila/probe7]
connect_bd_net [get_bd_pins u280_diff_soc_0/u280Debug_lsu_paddr] [get_bd_pins u280_stall_ila/probe8]
connect_bd_net [get_bd_pins u280_diff_soc_0/u280Debug_backend_mgu_writeback_pc] [get_bd_pins u280_stall_ila/probe9]
connect_bd_net [get_bd_pins u280_diff_soc_0/u280Debug_ddr_araddr] [get_bd_pins u280_stall_ila/probe10]
connect_bd_net [get_bd_pins u280_diff_soc_0/u280Debug_ddr_ar_ctrl] [get_bd_pins u280_stall_ila/probe11]
connect_bd_net [get_bd_pins u280_diff_soc_0/u280Debug_ddr_rdata] [get_bd_pins u280_stall_ila/probe12]
connect_bd_net [get_bd_pins u280_diff_soc_0/u280Debug_ddr_r_ctrl] [get_bd_pins u280_stall_ila/probe13]
connect_bd_net [get_bd_pins u280_diff_soc_0/u280Debug_ddr_awaddr] [get_bd_pins u280_stall_ila/probe14]
connect_bd_net [get_bd_pins u280_diff_soc_0/u280Debug_ddr_aw_ctrl] [get_bd_pins u280_stall_ila/probe15]
connect_bd_net [get_bd_pins u280_diff_soc_0/u280Debug_ddr_wdata] [get_bd_pins u280_stall_ila/probe16]
connect_bd_net [get_bd_pins u280_diff_soc_0/u280Debug_ddr_w_ctrl] [get_bd_pins u280_stall_ila/probe17]
connect_bd_net [get_bd_pins u280_diff_soc_0/u280Debug_ddr_b_ctrl] [get_bd_pins u280_stall_ila/probe18]
connect_bd_net [get_bd_pins u280_diff_soc_0/cpu_clk] [get_bd_pins axi_mem_clock_converter/s_axi_aclk] [get_bd_pins proc_sys_reset_2/slowest_sync_clk]
connect_bd_net [get_bd_pins xdma_0/axi_aclk] [get_bd_pins axi_bypass_clock_converter/s_axi_aclk] [get_bd_pins axi_gpio_clock_converter/s_axi_aclk] [get_bd_pins axis_c2h_clock_converter/m_axis_aclk]

connect_bd_net [get_bd_ports pcie_perstn] [get_bd_pins xdma_0/sys_rst_n]
connect_bd_net [get_bd_ports resetn] [get_bd_pins proc_sys_reset_0/ext_reset_in] [get_bd_pins proc_sys_reset_1/ext_reset_in] [get_bd_pins resetn_inv/Op1]
connect_bd_net [get_bd_pins resetn_inv/Res] [get_bd_pins clk_wiz_0/reset] [get_bd_pins ddr4_0/sys_rst]
connect_bd_net [get_bd_pins ddr4_0/c0_init_calib_complete] [get_bd_pins proc_sys_reset_0/dcm_locked]
connect_bd_net [get_bd_pins proc_sys_reset_0/peripheral_reset] [get_bd_pins reset_or/Op1]
connect_bd_net [get_bd_pins axi_gpio_0/gpio_io_o] [get_bd_pins gpio_cpu_reset_slice/Din] [get_bd_pins gpio_c2h_reset_slice/Din]
connect_bd_net [get_bd_pins axi_gpio_0/gpio_io_o] [get_bd_pins u280_diff_soc_0/perf_control]
connect_bd_net [get_bd_pins u280_diff_soc_0/perf_read_data] [get_bd_pins axi_gpio_0/gpio2_io_i]
connect_bd_net [get_bd_pins proc_sys_reset_0/peripheral_reset] [get_bd_pins u280_diff_soc_0/ref_reset]
connect_bd_net [get_bd_pins gpio_cpu_reset_slice/Dout] [get_bd_pins reset_or/Op2]
connect_bd_net [get_bd_pins reset_or/Res] [get_bd_pins cpu_resetn_inv/Op1]
connect_bd_net [get_bd_pins cpu_resetn_inv/Res] [get_bd_pins proc_sys_reset_2/ext_reset_in]
connect_bd_net [get_bd_pins ddr4_0/c0_init_calib_complete] [get_bd_pins proc_sys_reset_2/dcm_locked]
connect_bd_net [get_bd_pins proc_sys_reset_2/peripheral_reset] [get_bd_pins u280_diff_soc_0/reset]
connect_bd_net [get_bd_pins gpio_c2h_reset_slice/Dout] [get_bd_pins c2h_resetn_inv/Op1]
connect_bd_net [get_bd_pins c2h_resetn_inv/Res] [get_bd_pins c2h_s_resetn_and/Op2] [get_bd_pins c2h_m_resetn_and/Op2]
connect_bd_net [get_bd_pins proc_sys_reset_0/peripheral_aresetn] [get_bd_pins c2h_s_resetn_and/Op1]
connect_bd_net [get_bd_pins xdma_0/axi_aresetn] [get_bd_pins c2h_m_resetn_and/Op1]
connect_bd_net [get_bd_pins c2h_s_resetn_and/Res] [get_bd_pins c2h_s_axis_reset/ext_reset_in]
connect_bd_net [get_bd_pins c2h_m_resetn_and/Res] [get_bd_pins c2h_m_axis_reset/ext_reset_in]
connect_bd_net [get_bd_pins clk_wiz_0/clk_out1] [get_bd_pins c2h_s_axis_reset/slowest_sync_clk]
connect_bd_net [get_bd_pins xdma_0/axi_aclk] [get_bd_pins c2h_m_axis_reset/slowest_sync_clk]
connect_bd_net [get_bd_pins ddr4_0/c0_init_calib_complete] [get_bd_pins c2h_s_axis_reset/dcm_locked] [get_bd_pins c2h_m_axis_reset/dcm_locked]
connect_bd_net [get_bd_pins c2h_s_axis_reset/peripheral_aresetn] [get_bd_pins axis_c2h_clock_converter/s_axis_aresetn]
connect_bd_net [get_bd_pins c2h_m_axis_reset/peripheral_aresetn] [get_bd_pins axis_c2h_clock_converter/m_axis_aresetn]
connect_bd_net [get_bd_pins proc_sys_reset_0/interconnect_aresetn] [get_bd_pins axi_gpio_clock_converter/m_axi_aresetn] [get_bd_pins axi_gpio_0/s_axi_aresetn]
connect_bd_net [get_bd_pins xdma_0/axi_aresetn] [get_bd_pins axi_gpio_clock_converter/s_axi_aresetn] [get_bd_pins axi_bypass_clock_converter/s_axi_aresetn]
connect_bd_net [get_bd_pins proc_sys_reset_2/peripheral_aresetn] [get_bd_pins axi_mem_clock_converter/s_axi_aresetn]
connect_bd_net [get_bd_pins proc_sys_reset_1/interconnect_aresetn] [get_bd_pins axi_bypass_clock_converter/m_axi_aresetn] [get_bd_pins axi_mem_clock_converter/m_axi_aresetn] [get_bd_pins axi_ddr_smartconnect/aresetn] [get_bd_pins ddr4_0/c0_ddr4_aresetn]
connect_bd_net [get_bd_pins util_ds_buf/IBUF_DS_ODIV2] [get_bd_pins xdma_0/sys_clk]
connect_bd_net [get_bd_pins util_ds_buf/IBUF_OUT] [get_bd_pins xdma_0/sys_clk_gt]
connect_bd_net [get_bd_pins xdma_irq_zero/dout] [get_bd_pins xdma_0/usr_irq_req]

set gpio_seg [get_bd_addr_segs axi_gpio_0/S_AXI/Reg]
assign_bd_address -offset 0x00000000 -range 0x00008000 -target_address_space [get_bd_addr_spaces xdma_0/M_AXI_LITE] $gpio_seg
set ddr_seg [get_bd_addr_segs ddr4_0/C0_DDR4_MEMORY_MAP/C0_DDR4_ADDRESS_BLOCK]
assign_bd_address -offset 0x00000000 -range 0x200000000 -target_address_space [get_bd_addr_spaces u280_diff_soc_0/M_AXI_MEM] $ddr_seg
assign_bd_address -offset 0x00000000 -range 0x00100000 -target_address_space [get_bd_addr_spaces xdma_0/M_AXI_BYPASS] $ddr_seg
set ddr_ctrl_seg [get_bd_addr_segs ddr4_0/C0_DDR4_MEMORY_MAP_CTRL/C0_REG]
assign_bd_address -offset 0x00000000 -range 0x00001000 -target_address_space [get_bd_addr_spaces axi_tieoff_master_0/TIEOFF_M_AXI_CTRL_0] $ddr_ctrl_seg

validate_bd_design
save_bd_design
set bd_file [get_files [file join $project_dir u280_difftest.srcs sources_1 bd u280_difftest u280_difftest.bd]]
generate_target all $bd_file
set wrapper_file [make_wrapper -files $bd_file -top]
add_files -norecurse $wrapper_file
update_compile_order -fileset sources_1
set_property top u280_difftest_wrapper [current_fileset]
puts "U280_DIFFTEST_BLOCK_DESIGN_VALIDATED"
close_project
exit 0
