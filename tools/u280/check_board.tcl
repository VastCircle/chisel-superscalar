puts "AVAILABLE_AU280_PARTS=[get_board_parts -quiet *au280*]"
foreach board [get_board_parts -quiet *au280*] {
  puts "AU280_PART=$board FPGA=[get_property PART_NAME $board]"
}
set repo_dir [file normalize [file join [file dirname [info script]] ../..]]
source [file join $repo_dir generators/chipyard/sims/firesim/platforms/xilinx_alveo_u280/cl_firesim/scripts/au280_2021.1.tcl]
create_project -in_memory -part $part
set_property board_part $board_part [current_project]
puts "VERIFIED_AU280_BOARD_PART=[get_property BOARD_PART [current_project]]"
exit
