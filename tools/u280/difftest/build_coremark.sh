#!/usr/bin/env bash
set -euo pipefail

repo_dir="$(cd -- "$(dirname -- "$0")/../../.." && pwd)"
iterations="${1:-1000}"
timer_hz="${COREMARK_CPU_HZ:-60000000}"
for value in "$iterations" "$timer_hz"; do
  if [[ ! "$value" =~ ^[1-9][0-9]*$ ]]; then
    echo "Usage: COREMARK_CPU_HZ=60000000 bash tools/u280/difftest/build_coremark.sh POSITIVE_ITERATIONS" >&2
    exit 2
  fi
done
output_dir="$repo_dir/build/u280-difftest/coremark-60mhz/iterations-$iterations"
mkdir -p "$output_dir" "$repo_dir/build/u280-difftest/coremark-60mhz/runtime"
export TMPDIR="$repo_dir/build/u280-difftest/coremark-60mhz/runtime"
make -C "$repo_dir/workload/riscv-coremark/coremark" \
  PORT_DIR=../riscv64-baremetal compile ITERATIONS="$iterations" \
  CC="${RISCV_CC:-riscv64-unknown-elf-gcc}" OPATH="$output_dir/" REBUILD=1 \
  "PORT_CFLAGS=-O2 -march=rv64imac -mabi=lp64 -mcmodel=medany -static -std=gnu99 -fno-common -fno-tree-loop-distribute-patterns -fno-builtin-printf -nostdlib -nostartfiles -isystem /usr/include/newlib -DCOREMARK_CPU_HZ=${timer_hz}UL -T ../riscv64-baremetal/link.ld" \
  LFLAGS_END=-lgcc
printf 'ELF: %s/coremark.bare.riscv\n' "$output_dir"
