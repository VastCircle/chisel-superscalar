#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../.." && pwd)"
CY_DIR="$ROOT_DIR/generators/chipyard"
FS_DIR="$CY_DIR/sims/firesim"
OUT_DIR="$ROOT_DIR/build/u280-current-generator"
action="${1:-rtl}"

case "$action" in
  prepare)
    exec python3 "$ROOT_DIR/tools/u280/prepare_sources.py"
    ;;
  rtl|driver|verilator|replace-rtl|bitstream|smoke) ;;
  *) echo "Usage: bash tools/u280/run.sh [prepare|rtl|driver|verilator|replace-rtl|bitstream|smoke]" >&2; exit 2 ;;
esac

if [[ ! -f "$OUT_DIR/source-manifest.json" ]]; then
  python3 "$ROOT_DIR/tools/u280/prepare_sources.py"
fi
python3 "$ROOT_DIR/tools/u280/prepare_sources.py" --check
mkdir -p "$OUT_DIR/classpath" "$OUT_DIR/logs" "$OUT_DIR/goldengate" "$ROOT_DIR/build/firesim-tmp"
cd "$FS_DIR"
set +u
source sourceme-manager.sh --skip-ssh-setup
set -euo pipefail
# Generated env.sh files still refer to a historical /home checkout.
export CY_DIR="$ROOT_DIR/generators/chipyard"
export FS_DIR="$CY_DIR/sims/firesim"
export SUPERSCALAR_SOURCE_DIR="$OUT_DIR/src/main/scala"
export SUPERSCALAR_FIRECHIP_DIR="$ROOT_DIR/tools/u280/firechip"
export FIRESIM_ENV_SOURCED=1
export TMPDIR="$ROOT_DIR/build/firesim-tmp"
export JAVA_HOME="${U280_JAVA_HOME:-/usr/lib/jvm/java-17-openjdk-amd64}"
export PATH="$JAVA_HOME/bin:$PATH"
export JAVA_OPTS="-Xms2G -Xmx12G -Xss8M"
export JAVA_TOOL_OPTIONS="-Xmx12G -Xss8M -Djava.io.tmpdir=$TMPDIR"

# Assemble explicitly: the old Chipyard export must not determine cache freshness.
cd "$CY_DIR"
sbt 'project firechip' \
  "set assembly / assemblyOutputPath := file(\"$OUT_DIR/classpath/firechip.jar\")" \
  assembly > "$OUT_DIR/logs/assembly.log" 2>&1

make -C "$CY_DIR/sims/firesim-staging" \
  SBT_PROJECT=firechip MODEL=CurrentSuperscalarFireSim MODEL_PACKAGE=firechip.chip \
  CONFIG=CurrentSuperscalarFireSimConfig CONFIG_PACKAGE=firechip.chip \
  GENERATOR_PACKAGE=chipyard EXTRA_CHISEL_OPTIONS=--emit-legacy-sfc \
  GENERATOR_CLASSPATH="$OUT_DIR/classpath/firechip.jar" \
  sim_dir="$OUT_DIR/staging" firrtl > "$OUT_DIR/logs/elaborate.log" 2>&1

design=firechip.chip.CurrentSuperscalarFireSim.CurrentSuperscalarFireSimConfig
target_dir="$OUT_DIR/staging/generated-src/$design"
python3 - "$target_dir/$design.dts" <<'PY'
from pathlib import Path
import sys
device_tree = Path(sys.argv[1]).read_text()
if device_tree.count("serial@") != 1 or "serial@10000000 {" not in device_tree:
    raise SystemExit("Expected exactly one UART at 0x10000000; inspect generated DTS")
print("Verified generated UART address: 0x10000000")
PY
make_target="$action"
[[ "$action" == rtl ]] && make_target=verilog
[[ "$action" == driver ]] && make_target=xilinx_alveo_u280
[[ "$action" == bitstream ]] && make_target=replace-rtl
[[ "$action" == smoke ]] && make_target=verilator
if [[ "$make_target" == replace-rtl ]]; then
  # Platform templates contain relative links to the U200 platform. Materialize
  # them before relocating the project outside FireSim's platforms directory.
  python3 - "$FS_DIR/platforms/xilinx_alveo_u280/cl_firesim" "$OUT_DIR/fpga" <<'PY'
from pathlib import Path
import shutil
import sys
source, destination = map(Path, sys.argv[1:])
destination.mkdir(parents=True, exist_ok=True)
for path in source.rglob("*"):
    target = destination / path.relative_to(source)
    if target.is_symlink():
        target.unlink()
shutil.copytree(source, destination, symlinks=False, dirs_exist_ok=True)
(destination / "stamp").touch()
PY
fi

make -C "$FS_DIR/sim" PLATFORM=xilinx_alveo_u280 TARGET_PROJECT=firesim \
  TARGET_PROJECT_MAKEFRAG="$ROOT_DIR/tools/u280/makefrag" \
  DESIGN=CurrentSuperscalarFireSim TARGET_CONFIG=CurrentSuperscalarFireSimConfig \
  PLATFORM_CONFIG=BaseXilinxAlveoU280Config \
  FIRRTL_FILE="$target_dir/$design.sfc.fir" ANNO_FILE="$target_dir/$design.anno.json" \
  GENERATED_DIR="$OUT_DIR/goldengate" OUTPUT_DIR="$OUT_DIR/output" \
  fpga_work_dir="$OUT_DIR/fpga" \
  "$make_target" > "$OUT_DIR/logs/$action.log" 2>&1
if [[ "$action" == replace-rtl || "$action" == bitstream ]]; then
  cp "$FS_DIR/platforms/xilinx_alveo_u280/cl_firesim/scripts/au280_2021.1.tcl" \
    "$OUT_DIR/fpga/scripts/au280_2021.1.tcl"
fi
if [[ "$action" == bitstream ]]; then
  bash "$FS_DIR/platforms/xilinx_alveo_u280/build-bitstream.sh" \
    --cl_dir "$OUT_DIR/fpga" --frequency 60 --strategy TIMING --board au280 \
    > "$OUT_DIR/logs/vivado.log" 2>&1
fi
if [[ "$action" == smoke ]]; then
  riscv64-unknown-elf-gcc -nostdlib -nostartfiles -march=rv64ima -mabi=lp64 -mcmodel=medany -mno-relax -Wl,--no-relax -T "$ROOT_DIR/tools/u280/smoke.ld" "$ROOT_DIR/tools/u280/smoke.S" -o "$OUT_DIR/smoke.elf"
  mkdir -p "$OUT_DIR/smoke-run"
  cd "$OUT_DIR/smoke-run"
  ../goldengate/VCurrentSuperscalarFireSim +permissive +max-cycles=1000000 +fesvr-step-size=128 +blkdev-in-mem0=128 +permissive-off ../smoke.elf </dev/null > console.log 2>&1
  grep -Fq 'SUPERSCALAR U280 UART PASS' console.log
  grep -Fq '*** PASSED ***' console.log
  echo "UART and HTIF smoke passed; console: $OUT_DIR/smoke-run/console.log"
fi
echo "Completed $action; logs: $OUT_DIR/logs"
