set script_dir [file dirname [file normalize [info script]]]
set repo_dir [file normalize [file join $script_dir ../../..]]
set work_dir [file join $repo_dir build u280-difftest]
if {[info exists ::env(U280_DIFFTEST_BUILD_DIR)]} {
  set work_dir [file normalize $::env(U280_DIFFTEST_BUILD_DIR)]
}
set project_dir [file join $work_dir synth-project]
set rtl_file [file join $work_dir rtl SimTop.sv]
set collateral_dir [file join $work_dir build generated-src]

if {![file isfile $rtl_file]} {
  error "Missing $rtl_file; generate DiffTest FPGA RTL first"
}

source [file join $repo_dir generators/chipyard/sims/firesim/platforms/xilinx_alveo_u280/cl_firesim/scripts/au280_2021.1.tcl]
create_project -force u280_difftest_synth $project_dir -part $part
set_property board_part $board_part [current_project]

set_property include_dirs [list $collateral_dir] [current_fileset]
set_property verilog_define SYNTHESIS [current_fileset]
read_verilog -sv $rtl_file
synth_design -top SimTop -part $part -flatten_hierarchy none
report_utilization -file [file join $work_dir synth-utilization.rpt]
report_timing_summary -file [file join $work_dir synth-timing.rpt]
puts "DIFFTEST_SOC_SYNTHESIS_COMPLETE"
close_project
exit 0
