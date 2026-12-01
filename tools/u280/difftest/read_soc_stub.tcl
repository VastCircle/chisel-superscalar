set repo_dir [file normalize [file join [file dirname [info script]] ../../..]]
set build_dir [file join $repo_dir build u280-difftest]
if {[info exists ::env(U280_DIFFTEST_BUILD_DIR)]} {
  set build_dir [file normalize $::env(U280_DIFFTEST_BUILD_DIR)]
}
set stub_path [file join $build_dir u280_diff_soc_synth_stub.v]
if {![file isfile $stub_path]} {
  error "Missing U280 DiffTest SoC synthesis stub: $stub_path"
}
read_verilog -library xil_defaultlib $stub_path
