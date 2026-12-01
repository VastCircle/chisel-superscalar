set script_dir [file dirname [file normalize [info script]]]
set repo_dir [file normalize [file join $script_dir ../../..]]
set build_dir [file join $repo_dir build u280-difftest]
if {[info exists ::env(U280_DIFFTEST_BUILD_DIR)]} {
  set build_dir [file normalize $::env(U280_DIFFTEST_BUILD_DIR)]
}
set checkpoint_name u280_difftest_u280_diff_soc_0_0.dcp
set run_dcp [file join $build_dir vivado u280_difftest.runs u280_difftest_u280_diff_soc_0_0_synth_1 $checkpoint_name]
set soc_dcp [file join $build_dir vivado u280_difftest.gen sources_1 bd u280_difftest ip u280_difftest_u280_diff_soc_0_0 $checkpoint_name]

if {![file isfile $run_dcp]} {
  error "SoC OOC synthesis completed without checkpoint $run_dcp"
}
file mkdir [file dirname $soc_dcp]
file copy -force $run_dcp $soc_dcp
if {[file size $run_dcp] != [file size $soc_dcp]} {
  error "SoC OOC checkpoint copy size mismatch: source=$run_dcp target=$soc_dcp"
}
puts "U280_SOC_OOC_CHECKPOINT_SYNCED source=$run_dcp size=[file size $run_dcp] target=$soc_dcp"
