set script_dir [file dirname [file normalize [info script]]]
set repo_dir [file normalize [file join $script_dir ../../..]]
set build_dir [file join $repo_dir build u280-difftest]
if {[info exists ::env(U280_DIFFTEST_BUILD_DIR)]} {
  set build_dir [file normalize $::env(U280_DIFFTEST_BUILD_DIR)]
}
set project_file [file join $build_dir vivado u280_difftest.xpr]

if {![file isfile $project_file]} {
  error "Missing $project_file; create and synthesize the U280 block design first"
}

open_project $project_file
set_param general.maxThreads 2
set synth_status [get_property STATUS [get_runs synth_1]]
if {![string match "*Complete!*" $synth_status]} {
  error "U280 DiffTest synthesis is not complete: $synth_status"
}

set impl_run [get_runs impl_1]
reset_run $impl_run
launch_runs $impl_run -to_step write_bitstream -jobs 8
wait_on_run $impl_run

set impl_status [get_property STATUS $impl_run]
if {![string match "*Complete!*" $impl_status]} {
  error "U280 DiffTest implementation failed: $impl_status"
}

open_run $impl_run
report_utilization -file [file join $build_dir implementation-utilization.rpt]
report_timing_summary -file [file join $build_dir implementation-timing.rpt]
report_drc -file [file join $build_dir implementation-drc.rpt]

set bitstream [file join [get_property DIRECTORY $impl_run] u280_difftest_wrapper.bit]
if {![file isfile $bitstream]} {
  error "Implementation completed but bitstream is missing: $bitstream"
}
puts "U280_DIFFTEST_BITSTREAM=$bitstream"
close_project
exit 0
