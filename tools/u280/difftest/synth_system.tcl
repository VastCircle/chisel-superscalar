set script_dir [file dirname [file normalize [info script]]]
set repo_dir [file normalize [file join $script_dir ../../..]]
set build_dir [file join $repo_dir build u280-difftest]
if {[info exists ::env(U280_DIFFTEST_BUILD_DIR)]} {
  set build_dir [file normalize $::env(U280_DIFFTEST_BUILD_DIR)]
}
set project_file [file join $build_dir vivado u280_difftest.xpr]

if {![file isfile $project_file]} {
  error "Missing $project_file; create the validated U280 block design first"
}

open_project $project_file
set_param general.maxThreads 2
set_property top u280_difftest_wrapper [current_fileset]
set_property verilog_define SYNTHESIS [current_fileset]
set difftest_header [file join $build_dir build generated-src DifftestMacros.v]
set soc_rtl [file join $script_dir U280DiffSoc.sv]
set perf_rtl [file join $script_dir U280PerfMailbox.sv]
set simtop_rtl [file join $build_dir rtl SimTop.sv]
if {![file isfile $difftest_header]} {
  error "Missing generated DiffTest macro header $difftest_header"
}
if {![file isfile $soc_rtl]} {
  error "Missing U280 DiffTest SoC wrapper $soc_rtl"
}
if {![file isfile $simtop_rtl]} {
  error "Missing generated DiffTest SimTop $simtop_rtl"
}
add_files -fileset sources_1 -norecurse $difftest_header
set_property file_type {Verilog Header} [get_files $difftest_header]
set_property include_dirs [list [file dirname $difftest_header]] [current_fileset]
# A fresh project has no OOC fileset until its IP run is created.
set soc_xci_path [file join $build_dir vivado u280_difftest.srcs sources_1 bd u280_difftest ip u280_difftest_u280_diff_soc_0_0 u280_difftest_u280_diff_soc_0_0.xci]
set soc_fileset_name u280_difftest_u280_diff_soc_0_0
if {[llength [get_filesets -quiet $soc_fileset_name]] == 0} {
  set soc_xci_file [get_files -all -quiet $soc_xci_path]
  if {[llength $soc_xci_file] != 1} {
    error "Expected one U280 DiffTest SoC module-reference XCI, found [llength $soc_xci_file]"
  }
  create_ip_run $soc_xci_file
}

add_files -fileset u280_difftest_u280_diff_soc_0_0 -norecurse $difftest_header
set_property file_type {Verilog Header} [get_files -of_objects [get_filesets u280_difftest_u280_diff_soc_0_0] $difftest_header]
set_property include_dirs [list [file dirname $difftest_header]] [get_filesets u280_difftest_u280_diff_soc_0_0]
add_files -fileset u280_difftest_u280_diff_soc_0_0 -norecurse $soc_rtl
add_files -fileset u280_difftest_u280_diff_soc_0_0 -norecurse $perf_rtl
set_property file_type SystemVerilog [get_files -of_objects [get_filesets u280_difftest_u280_diff_soc_0_0] $perf_rtl]
set_property file_type Verilog [get_files -of_objects [get_filesets u280_difftest_u280_diff_soc_0_0] $soc_rtl]
add_files -fileset u280_difftest_u280_diff_soc_0_0 -norecurse $simtop_rtl
set_property file_type SystemVerilog [get_files -of_objects [get_filesets u280_difftest_u280_diff_soc_0_0] $simtop_rtl]
set_property verilog_define [list SYNTHESIS SIM_TOP_MODULE_NAME=u280_difftest_u280_diff_soc_0_0.inst.sim] [get_filesets u280_difftest_u280_diff_soc_0_0]
set bd_file [get_files [file join $build_dir vivado u280_difftest.srcs sources_1 bd u280_difftest u280_difftest.bd]]
generate_target all $bd_file
update_compile_order -fileset sources_1

# The module reference is synthesized out of context. Export its checkpoint
# before the top-level run consumes the block-design IP products.
set soc_run [get_runs u280_difftest_u280_diff_soc_0_0_synth_1]
set soc_xci [get_files -of_objects [get_filesets $soc_fileset_name] *.xci]
if {[llength $soc_xci] != 1} {
  error "Expected one U280 DiffTest SoC module-reference XCI, found [llength $soc_xci]"
}

set soc_dcp [file join $build_dir vivado u280_difftest.gen sources_1 bd u280_difftest ip u280_difftest_u280_diff_soc_0_0 u280_difftest_u280_diff_soc_0_0.dcp]
set run_dcp [file join [get_property DIRECTORY $soc_run] [file tail $soc_dcp]]
set soc_checkpoint_hook [file join $script_dir copy_soc_checkpoint.tcl]
set newest_soc_source 0
foreach source [list $soc_rtl $simtop_rtl $perf_rtl] {
  set newest_soc_source [expr {max($newest_soc_source, [file mtime $source])}]
}
set need_soc_synth [expr {![file isfile $run_dcp] || [file mtime $run_dcp] < $newest_soc_source}]
set soc_status [get_property STATUS $soc_run]
if {$need_soc_synth} {
  reset_run $soc_run
  set_property STEPS.SYNTH_DESIGN.TCL.POST $soc_checkpoint_hook $soc_run
  launch_runs $soc_run
  wait_on_run $soc_run
  set soc_status [get_property STATUS $soc_run]
  if {![string match "*Complete!*" $soc_status]} {
    error "U280 DiffTest SoC OOC synthesis failed: $soc_status"
  }
} else {
  puts "Reusing fresh SoC OOC checkpoint; run status is $soc_status"
}
set_property STEPS.SYNTH_DESIGN.TCL.POST $soc_checkpoint_hook $soc_run

set soc_stub [file join $build_dir u280_diff_soc_synth_stub.v]
open_run $soc_run
write_verilog -mode synth_stub -force $soc_stub
close_design
add_files -fileset sources_1 -norecurse $soc_stub
set_property file_type Verilog [get_files $soc_stub]

export_ip_user_files -of_objects $soc_xci -no_script -sync -force
if {![file isfile $run_dcp]} {
  error "OOC synthesis completed but the SoC checkpoint is missing: $run_dcp"
}
file mkdir [file dirname $soc_dcp]
puts "U280_SOC_OOC_CHECKPOINT_SOURCE=$run_dcp size=[file size $run_dcp]"
puts "U280_SOC_OOC_CHECKPOINT_TARGET=$soc_dcp"
file copy -force $run_dcp $soc_dcp
if {[file size $run_dcp] != [file size $soc_dcp]} {
  error "SoC OOC checkpoint copy size mismatch: source=$run_dcp target=$soc_dcp"
}

set top_synth_run [get_runs synth_1]
set stub_hook [file join $script_dir read_soc_stub.tcl]
set stitch_hook [file join $script_dir stitch_soc_checkpoint.tcl]
set_property STEPS.SYNTH_DESIGN.TCL.PRE $stub_hook $top_synth_run
set_property STEPS.SYNTH_DESIGN.TCL.POST $stitch_hook $top_synth_run
reset_run $top_synth_run
launch_runs $top_synth_run -jobs 8
wait_on_run synth_1

set synth_status [get_property STATUS $top_synth_run]
if {![string match "*Complete!*" $synth_status]} {
  error "U280 DiffTest synthesis failed: $synth_status"
}

open_run $top_synth_run
report_utilization -file [file join $build_dir synth-system-utilization.rpt]
report_timing_summary -file [file join $build_dir synth-system-timing.rpt]
puts "U280_DIFFTEST_SYSTEM_SYNTHESIS_COMPLETE"
close_project
exit 0
