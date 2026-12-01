set repo_dir [file normalize [file join [file dirname [info script]] ../../..]]
set build_dir [file join $repo_dir build u280-difftest]
if {[info exists ::env(U280_DIFFTEST_BUILD_DIR)]} {
  set build_dir [file normalize $::env(U280_DIFFTEST_BUILD_DIR)]
}
set checkpoint_path [file join $build_dir vivado u280_difftest.gen sources_1 bd u280_difftest ip u280_difftest_u280_diff_soc_0_0 u280_difftest_u280_diff_soc_0_0.dcp]
if {![file isfile $checkpoint_path]} {
  error "Missing U280 DiffTest SoC OOC checkpoint: $checkpoint_path"
}
read_checkpoint -cell u280_difftest_i/u280_diff_soc_0 $checkpoint_path

# Vivado writes the initial synthesis checkpoint before invoking the post hook.
# Persist the stitched hierarchy so impl_1 consumes the SoC netlist.
set wrapper_dcp [file normalize [file join [pwd] u280_difftest_wrapper.dcp]]
write_checkpoint -force $wrapper_dcp
puts "U280_DIFFTEST_STITCHED_CHECKPOINT=$wrapper_dcp"
