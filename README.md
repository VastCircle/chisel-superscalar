# Superscalar RISC-V Core

This repository contains a Chisel-based RV64 superscalar processor and its
simulation, Difftest, and U280 FPGA flows.

## Layout

- `src/main/scala/`: processor RTL and generators.
- `src/test/scala/`: ChiselTest and ScalaTest suites.
- `sim/`: Verilator/VCS simulation harnesses.
- `test/`: standalone RTL testbenches and regression assets.
- `tools/u280/`: U280 programming, Difftest, DDR staging, and Vivado scripts.
- `workload/`: bare-metal, Linux, OpenSBI, and benchmark images.
- `generators/`, `Utility/`, and `difftest/`: checked-out submodules.
- `build/`: generated build and experiment output; it is local-only.

Before making changes, read [CONTRIBUTING.md](CONTRIBUTING.md), the repository
[agent instructions](AGENTS.md), and the canonical
[BOOM-inspired naming conventions](docs/NAMING.md). These rules are shared by
terminal and editor workflows. The [migration record](docs/NAMING-MIGRATION.md)
maps old names to new names and documents the affected tests and debug tools.

## Common Commands

```bash
mill compileAll
mill superscalar.test
mill superscalar.test.testOnly superscalar.CoreTest
make emu EMU_TRACE=fst -j2
```

Difftest uses the shared NEMU library at `../xs-env/NEMU/build-shared/` by
default. Set `NEMU_HOME` or `REF_SO` when using another NEMU build.

Generate a Difftest RTL image with a selected core profile:

```bash
make sim-verilog CORE_CONFIG=baseline
```

The U280 Linux runner stages the kernel, initramfs, and DTB through XDMA. It
can run with NEMU comparison enabled (default) or in observation mode:

```bash
python3 tools/u280/difftest/run_linux.py \
  --xdma-id 2 \
  --host build/u280-difftest/build/fpga-host-linux-watch

python3 tools/u280/difftest/run_linux.py \
  --xdma-id 2 \
  --host build/u280-difftest/build/fpga-host-linux-watch \
  --no-difftest --scrub-ddr-bytes 0
```

The runner writes a per-run `result.json` and keeps logs below the selected
output directory. Do not commit generated RTL, bitstreams, waveforms, or
Vivado work directories.
