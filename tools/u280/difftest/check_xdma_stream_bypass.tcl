set script_dir [file dirname [file normalize [info script]]]
set repo_dir [file normalize [file join $script_dir ../../..]]
set build_dir [file join $repo_dir build u280-difftest xdma-ip-check]
file mkdir $build_dir

source [file join $repo_dir generators/chipyard/sims/firesim/platforms/xilinx_alveo_u280/cl_firesim/scripts/au280_2021.1.tcl]
create_project -force u280_difftest_xdma $build_dir -part xcu280-fsvh2892-2L-e
set_property board_part $board_part [current_project]

create_ip -name xdma -vendor xilinx.com -library ip -version 4.1 -module_name xdma_0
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
  CONFIG.axist_bypass_size {1} \
  CONFIG.axist_bypass_scale {Megabytes} \
  CONFIG.pf0_bar0_64bit {true} \
  CONFIG.pf0_bar2_enabled {true} \
  CONFIG.pf0_bar2_size {1} \
  CONFIG.pf0_bar2_scale {Megabytes} \
  CONFIG.pciebar2axibar_axist_bypass {0x0000000000000000} \
] [get_ips xdma_0]

generate_target all [get_ips xdma_0]
generate_target instantiation_template [get_ips xdma_0]

set xdma_ip [get_ips xdma_0]
foreach property {CONFIG.xdma_axi_intf_mm CONFIG.axist_bypass_en CONFIG.axilite_master_en CONFIG.axil_master_64bit_en CONFIG.pf0_bar0_64bit CONFIG.pf0_bar0_size CONFIG.pf0_bar0_scale CONFIG.pf0_bar2_enabled CONFIG.pf0_bar2_size CONFIG.pf0_bar2_scale CONFIG.axist_bypass_size CONFIG.axist_bypass_scale CONFIG.pciebar2axibar_axist_bypass} {
  puts "CHECK $property=[get_property $property $xdma_ip]"
}

if {[get_property CONFIG.xdma_axi_intf_mm $xdma_ip] ne "AXI_Stream"} {
  error "XDMA stream mode was not applied"
}
if {[get_property CONFIG.axist_bypass_en $xdma_ip] ne "true"} {
  error "XDMA BAR2 bypass was not applied"
}
if {[get_property CONFIG.axilite_master_en $xdma_ip] ne "true"} {
  error "XDMA AXI-Lite master was not applied"
}
if {[get_property CONFIG.pf0_bar2_enabled $xdma_ip] ne "true"} {
  error "XDMA PF0 BAR2 is disabled; the host cannot map the DDR bypass window"
}
if {[get_property CONFIG.pf0_bar2_size $xdma_ip] ne "1" || [get_property CONFIG.pf0_bar2_scale $xdma_ip] ne "Megabytes"} {
  error "XDMA BAR2 must be 1 MB to match the host's mmap window"
}
if {[get_property CONFIG.pf0_bar0_size $xdma_ip] ne "128" || [get_property CONFIG.pf0_bar0_scale $xdma_ip] ne "Kilobytes"} {
  error "XDMA BAR0 must be 128 KB for the AXI-Lite control map"
}
puts "XDMA_STREAM_AND_DDR_BYPASS_CONFIGURED"
close_project
exit 0
