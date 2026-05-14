#!/usr/bin/env bash

set -euo pipefail

ROOT_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
CHIPYARD_DIR="${CHIPYARD_DIR:-$ROOT_DIR/generators/chipyard}"
SIM_DIR="$CHIPYARD_DIR/sims/verilator"
CONFIG="${CHIPYARD_CONFIG:-SuperscalarChipyardConfig}"
CONFIG_PACKAGE="${CHIPYARD_CONFIG_PACKAGE:-chipyard.config}"
DEFAULT_JAVA_HOME="/usr/lib/jvm/java-17-openjdk-amd64"
JAVA_HOME_OVERRIDE="${CHIPYARD_JAVA_HOME:-${JAVA_HOME:-}}"
DEFAULT_MAKE_JOBS="$(command -v nproc >/dev/null 2>&1 && nproc || echo 4)"
if [[ "$DEFAULT_MAKE_JOBS" -gt 64 ]]; then
  DEFAULT_MAKE_JOBS=64
fi
MAKE_JOBS="${CHIPYARD_MAKE_JOBS:-$DEFAULT_MAKE_JOBS}"

if [[ -z "$JAVA_HOME_OVERRIDE" && -d "$DEFAULT_JAVA_HOME" ]]; then
  JAVA_HOME_OVERRIDE="$DEFAULT_JAVA_HOME"
fi

usage() {
  cat <<EOF
Usage:
  ./chipyard.sh compile
  ./chipyard.sh verilog
  ./chipyard.sh sim
  ./chipyard.sh run-binary <elf>
  ./chipyard.sh run-binary-fast <elf>
  ./chipyard.sh run-binary-debug <elf>
  ./chipyard.sh clean
  ./chipyard.sh shell

Defaults:
  CHIPYARD_DIR=$CHIPYARD_DIR
  CHIPYARD_CONFIG=$CONFIG
  CHIPYARD_CONFIG_PACKAGE=$CONFIG_PACKAGE
  CHIPYARD_JAVA_HOME=${JAVA_HOME_OVERRIDE:-<unchanged>}
  CHIPYARD_MAKE_JOBS=$MAKE_JOBS

Examples:
  ./chipyard.sh sim
  ./chipyard.sh run-binary workload/hello.riscv
  CHIPYARD_CONFIG=MyConfig ./chipyard.sh verilog
EOF
}

die() {
  echo "chipyard.sh: $*" >&2
  exit 1
}

setup_env() {
  [[ -f "$CHIPYARD_DIR/env.sh" ]] || die "missing Chipyard env: $CHIPYARD_DIR/env.sh"

  local had_nounset=0
  case $- in
    *u*)
      had_nounset=1
      set +u
      ;;
  esac

  # shellcheck disable=SC1090
  source "$CHIPYARD_DIR/env.sh"

  if [[ "$had_nounset" -eq 1 ]]; then
    set -u
  fi

  if [[ -n "$JAVA_HOME_OVERRIDE" ]]; then
    export JAVA_HOME="$JAVA_HOME_OVERRIDE"
    export PATH="$JAVA_HOME/bin:$PATH"
  fi
}

check_tool() {
  local tool="$1"
  command -v "$tool" >/dev/null 2>&1 || die "missing required tool '$tool' after sourcing $CHIPYARD_DIR/env.sh"
}

run_make() {
  local target="$1"
  shift
  setup_env
  (
    cd "$SIM_DIR"
    make -j"$MAKE_JOBS" \
      CONFIG="$CONFIG" \
      CONFIG_PACKAGE="$CONFIG_PACKAGE" \
      "$@" \
      "$target"
  )
}

run_sbt_compile() {
  setup_env
  (
    cd "$CHIPYARD_DIR"
    sbt "project chipyard" compile
  )
}

main() {
  local cmd="${1:-help}"

  case "$cmd" in
    compile)
      run_sbt_compile
      ;;
    verilog)
      check_tool bash
      setup_env
      check_tool firtool
      run_make verilog
      ;;
    sim|build)
      check_tool bash
      setup_env
      check_tool firtool
      check_tool verilator
      run_make default
      ;;
    run-binary|run-binary-fast|run-binary-debug)
      shift || true
      [[ $# -ge 1 ]] || die "missing ELF path"
      local binary
      binary="$(realpath "$1")"
      [[ -f "$binary" ]] || die "binary not found: $binary"
      setup_env
      check_tool firtool
      check_tool verilator
      run_make "$cmd" "BINARY=$binary"
      ;;
    clean)
      run_make clean
      ;;
    shell)
      setup_env
      cd "$CHIPYARD_DIR"
      exec "${SHELL:-/bin/bash}" -i
      ;;
    help|-h|--help)
      usage
      ;;
    *)
      die "unknown command '$cmd'"
      ;;
  esac
}

main "$@"
