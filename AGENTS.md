# Repository Guidelines

## Project Structure & Module Organization
`src/main/scala/superscalar/` contains the core RTL, split into `frontend/`, `backend/`, `lsu/`, and `common/`. Top-level integration lives in `src/main/scala/top/` and `src/main/scala/soc/`. Scala/Chisel tests mirror that layout under `src/test/scala/superscalar/` (for example, `backend/datapath/DataPathIntegrationTest.scala`). `sim/` holds Verilator and C/C++ simulation harnesses, while `test/rename_tb/` is a standalone SystemVerilog testbench for rename logic. `difftest/`, `generators/rocket-chip/`, and `Utility/` are submodules; avoid incidental edits there.

## Build, Test, and Development Commands
Use Mill as the primary build system; the top-level `Makefile` still contains older `sbt` targets.

- `conda env create -f environment.yml && conda activate chisel-superscalar`: install the local Verilator/Python toolchain.
- `mill compileAll`: compile Rocket Chip deps, `difftest`, `Utility`, and the superscalar design.
- `mill superscalar.test`: run the full ScalaTest/ChiselTest suite.
- `mill superscalar.test.testOnly superscalar.CoreTest`: run one focused test class.
- `mill superscalar.runMain top.GenerateSimTop --target-dir build`: generate `build/SimTop.sv` for Difftest.
- `make emu EMU_TRACE=fst -j2`: build the Verilator emulator around `build/SimTop.sv`.
- `source env.sh && ./build/verilator-compile/emu -i workload/<image>.bin --diff "$REF_SO"`: run a workload against NEMU.
- `make -C test/rename_tb test`: regenerate rename RTL and run the standalone SV testbench.

## Coding Style & Naming Conventions
Follow the existing Scala/Chisel style: 2-space indentation, grouped imports, PascalCase for modules/classes, and camelCase for methods, signals, and helpers. Keep package paths aligned with the hardware block being changed. File naming is mixed (`IFU.scala`, `icache.scala`, `busytable.scala`); preserve local conventions instead of renaming files opportunistically. No root formatter is wired into Mill, so keep diffs minimal and match surrounding formatting.

## Testing Guidelines
Add new tests under the matching package path in `src/test/scala/` and suffix test files with `Test`. Prefer narrow `testOnly` runs while iterating, then finish with `mill superscalar.test`. For simulator-facing or memory-system changes, record the exact Difftest or workload command used for validation.

## Commit & Pull Request Guidelines
Recent commits follow a Conventional Commit style with scopes, such as `feat(frontend): pass the test_branch_comprehensive`. Keep commits narrowly scoped to one subsystem. PRs should summarize the affected pipeline stages, list the verification commands you ran, link related issues, and include waveforms or trace snippets only when they materially help review.
