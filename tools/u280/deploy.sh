#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd -- "$(dirname -- "$0")/../.." && pwd)"
if [[ "$EUID" -eq 0 ]]; then
  echo "Do not run the FireSim manager as root. Run as wzy; it invokes sudo only for FPGA helpers." >&2
  exit 2
fi
FS_DIR="$ROOT_DIR/generators/chipyard/sims/firesim"
OUT_DIR="$ROOT_DIR/build/u280-current-generator/deploy"
action=""
if (($#)); then action="$1"; fi

case "$action" in
  package)
    exec python3 "$ROOT_DIR/tools/u280/package_deploy.py"
    ;;
  infrasetup|runworkload) ;;
  *)
    echo "Usage: bash tools/u280/deploy.sh [package|infrasetup|runworkload]" >&2
    exit 2
    ;;
esac

for file in firesim-current-superscalar-u280.tar.gz driver-bundle-current-superscalar-u280.tar.gz config_hwdb.yaml config_runtime.yaml fpga-db.json; do
  [[ -e "$OUT_DIR/$file" ]] || {
    echo "Deployment package is incomplete; run: bash tools/u280/deploy.sh package" >&2
    exit 1
  }
done

EXPECTED_BDF="$(python3 -c 'import json,sys; print("0000:"+json.load(open(sys.argv[1]))[0]["bdf"])' "$OUT_DIR/fpga-db.json")"
SLOT0_BDF="$(lspci -D -d 10ee:903f | awk 'NR == 1 {print $1}')"
if [[ "$EXPECTED_BDF" != "$SLOT0_BDF" ]]; then
  echo "FPGA order changed: package slot 0 is $EXPECTED_BDF, current slot 0 is $SLOT0_BDF" >&2
  exit 1
fi

cd "$FS_DIR"
set +u
source sourceme-manager.sh --skip-ssh-setup
set -euo pipefail
export CY_DIR="$ROOT_DIR/generators/chipyard"
export FS_DIR
export SUPERSCALAR_SOURCE_DIR="$ROOT_DIR/build/u280-current-generator/src/main/scala"
export SUPERSCALAR_FIRECHIP_DIR="$ROOT_DIR/tools/u280/firechip"
export TMPDIR="$ROOT_DIR/build/firesim-tmp"
export PATH="/tools/Xilinx/Vivado/2021.1/bin:$PATH"
export JAVA_TOOL_OPTIONS="-Xmx12G -Xss8M -Djava.io.tmpdir=$TMPDIR"
mkdir -p "$TMPDIR"

if ! ssh-add -l >/dev/null 2>&1; then
  eval "$(ssh-agent -s)" >/dev/null
  trap 'ssh-agent -k >/dev/null' EXIT
fi
ssh-add "$HOME/.ssh/firesim.pem" >/dev/null
ssh -o BatchMode=yes localhost true
if ! ssh -o BatchMode=yes localhost sudo -n /usr/bin/true; then
  echo "Remote sudo is still password-protected. Check the later sudoers.d rule order and the NOPASSWD helper alias." >&2
  exit 1
fi

for check in \
  "sudo -n -l /usr/local/bin/firesim-remove-xdma-module" \
  "sudo -n -l /usr/local/bin/firesim-load-xdma-module" \
  "sudo -n -l /usr/local/bin/firesim-chmod-xdma-perm" \
  "sudo -n -l /usr/local/bin/firesim-change-pcie-perms 0000:21:00.0" \
  "sudo -n -l /usr/local/bin/firesim-fpga-util.py --bitstream $OUT_DIR/runfarm/sim_slot_0/xilinx_alveo_u280/firesim.bit --bdf 0000:21:00.0 --fpga-db $OUT_DIR/fpga-db.json --vivado-bin /tools/Xilinx/Vivado/2021.1/bin/vivado --hw-server-bin /tools/Xilinx/Vivado/2021.1/bin/hw_server"
do
  if ! ssh -o BatchMode=yes localhost "$check" >/dev/null 2>&1; then
    echo "Missing noninteractive sudo authorization for: $check" >&2
    echo "Ask the server administrator to authorize only the required FireSim FPGA helpers." >&2
    exit 1
  fi
done

firesim -c "$OUT_DIR/config_runtime.yaml" -a "$OUT_DIR/config_hwdb.yaml" "$action"
