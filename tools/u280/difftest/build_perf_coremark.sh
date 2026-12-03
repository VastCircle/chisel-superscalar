#!/usr/bin/env bash
# Build a result-producing runtime without changing the CoreMark algorithms.
set -euo pipefail
repo_dir=$(cd -- "$(dirname -- "$0")/../../.." && pwd)
iterations=${1:-1000}
out=${2:-"$repo_dir/build/u280-baseline-perf-workload/iterations-$iterations"}
if [[ ! "$iterations" =~ ^[1-9][0-9]*$ ]]; then
  echo "Iterations must be positive" >&2
  exit 2
fi
mkdir -p "$out"
out=$(cd "$out" && pwd)
if [[ -e "$out/coremark.bare.riscv" ]]; then
  echo "Refusing to overwrite existing workload: $out/coremark.bare.riscv" >&2
  exit 2
fi
python3 - "$repo_dir" "$out" <<'PY'
from pathlib import Path
import shutil, sys
root, out = map(Path, sys.argv[1:])
port = out / 'port'
shutil.copytree(root / 'workload/riscv-coremark/riscv64-baremetal', port)
p = port / 'core_portme.c'
s = p.read_text()
old = 'static CORETIMETYPE start_time_val, stop_time_val;'
assert s.count(old) == 1
s = s.replace(old, old + '\nstatic unsigned long perf_start_instret, perf_stop_instret;')
old = 'void start_time(void) {\n\tGETMYTIME(&start_time_val );'
assert s.count(old) == 1
s = s.replace(old, 'void start_time(void) {\n\tperf_start_instret = read_csr(instret);\n\tGETMYTIME(&start_time_val );')
old = '\tGETMYTIME(&stop_time_val );'
assert s.count(old) == 1
s = s.replace(old, old + '\n\tperf_stop_instret = read_csr(instret);')
old = 'void portable_fini(core_portable *p)\n{\n\tp->portable_id=0;'
assert s.count(old) == 1
s = s.replace(old, 'void portable_fini(core_portable *p)\n{\n\tee_printf("U280 timed instructions: %lu\\n", perf_stop_instret - perf_start_instret);\n\tp->portable_id=0;')
import os
if os.environ.get('VCS_PERF_MARKERS') == '1':
    marker = '''
static void perf_window_marker(unsigned int value) {
  volatile unsigned int *tx = (volatile unsigned int *)0x10000000UL;
  while (*tx & (1u << 31)) {}
  *tx = value;
  asm volatile("fence iorw, iorw" ::: "memory");
}
'''
    s = s.replace('void start_time(void) {', marker+'\nvoid start_time(void) {\n\tperf_window_marker(2);', 1)
    s = s.replace('perf_stop_instret = read_csr(instret);', 'perf_stop_instret = read_csr(instret);\n\tperf_window_marker(3);', 1)
p.write_text(s)
p = port / 'syscalls.c'
s = p.read_text()
old = 'static void __attribute__((noreturn)) xs_exit(uintptr_t code)\n{'
assert s.count(old) == 1
s = s.replace(old, old + '\n  printf("U280_PERF_EXIT code=%lu\\n", (unsigned long)code);\n  uartPutchar(4); // Independent mailbox completion; emitted after console output.\n')
p.write_text(s)
PY
mkdir -p "$out/compiler-tmp"
export TMPDIR="$out/compiler-tmp"
make -C "$repo_dir/workload/riscv-coremark/coremark" PORT_DIR="$out/port" \
  compile ITERATIONS="$iterations" CC="${RISCV_CC:-riscv64-unknown-elf-gcc}" \
  OPATH="$out/" REBUILD=1 \
  "PORT_CFLAGS=-O2 -march=rv64imac -mabi=lp64 -mcmodel=medany -static -std=gnu99 -fno-common -fno-tree-loop-distribute-patterns -fno-builtin-printf -nostdlib -nostartfiles -isystem /usr/include/newlib -DCOREMARK_CPU_HZ=50000000UL -T $out/port/link.ld" \
  LFLAGS_END=-lgcc
python3 - "$out" "$iterations" <<'PY'
from pathlib import Path
import hashlib, json, os, sys
out = Path(sys.argv[1])
elf = out / 'coremark.bare.riscv'
result = {'elf': str(elf), 'elf_sha256': hashlib.sha256(elf.read_bytes()).hexdigest(),
          'iterations': int(sys.argv[2]), 'clock_hz': 50000000,
          'algorithm_modified': False, 'completion': 'UART ASCII EOT after exit-code line',
          'vcs_window_markers': os.environ.get('VCS_PERF_MARKERS') == '1',
          'instruction_measurement': 'instret snapshots bracket cycle snapshots; includes measurement overhead',
          'port_sha256': {p.name: hashlib.sha256(p.read_bytes()).hexdigest()
                          for p in (out/'port').iterdir() if p.is_file()}}
(out/'workload-manifest.json').write_text(json.dumps(result, indent=2)+'\n')
print(json.dumps(result, indent=2))
PY
