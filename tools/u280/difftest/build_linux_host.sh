#!/usr/bin/env bash
set -euo pipefail
repo_dir=$(cd "$(dirname "$0")/../../.." && pwd)
linux_out=${1:-"$repo_dir/build/u280-difftest/linux-20261126"}
mkdir -p "$linux_out/compiler-tmp"
export TMPDIR="$linux_out/compiler-tmp"
riscv64-unknown-elf-gcc -O2 -march=rv64ima -mabi=lp64 -mcmodel=medany \
  -nostdlib -nostartfiles -fno-builtin -Wl,-Ttext=0x80000000,-e,_start \
  "$repo_dir/tools/u280/difftest/staged_loader.c" -o "$linux_out/staged-loader.elf"
make -C "$repo_dir/difftest" fpga-host \
  DESIGN_DIR="$repo_dir/build/u280-difftest" FPGA=1 USE_SERIAL_PORT=0 \
  USE_XDMA_DDR_LOAD=1 U280_DIFFTEST=1 \
  'CXX=g++ -DCONFIG_DIFFTEST_INTERNAL_STEP' \
  FPGA_CSRC_DIR="$repo_dir/tools/u280/difftest/linux-host" \
  FPGA_TARGET="$repo_dir/build/u280-difftest/build/fpga-host-linux-watch"
