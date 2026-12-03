#!/usr/bin/env bash
# Build an already-generated --perf-counters SimTop with valid DPI step timing.
set -euo pipefail
repo_dir=$(cd -- "$(dirname -- "$0")/../.." && pwd)
design=${1:?Usage: build_vcs.sh GENERATED_DESIGN_DIRECTORY}
design=$(cd -- "$design" && pwd)
test -s "$design/SimTop.sv"
test -s "$design/build/generated-src/diffstate.h"
mkdir -p "$design/build"
config="$design/build/performance-vcs.mk"
tmp=$(mktemp "$design/build/performance-vcs.XXXXXX")
trap 'rm -f -- "$tmp"' EXIT
cat > "$tmp" <<'MAKE'
include Makefile
# #0.1 must occur after the step latch NBA update, not in the same time slot.
VCS_FLAGS := $(subst -timescale=1ns/1ns,-timescale=1ns/1ps,$(VCS_FLAGS))
$(VCS_TARGET): $(DESIGN_DIR)/build/performance-vcs.mk
MAKE
if ! cmp -s -- "$tmp" "$config"; then
  cp -- "$tmp" "$config"
fi
make -C "$repo_dir/difftest" -f "$config" simv \
  NOOP_HOME="$design" DESIGN_DIR="$design" SIM_TOP_V="$design/SimTop.sv" \
  WITH_CHISELDB=0 WITH_CONSTANTIN=0 WITH_DRAMSIM3=0 \
  VCS="${VCS:-vcs}" VCS_JOBS="${VCS_JOBS:-1}"
