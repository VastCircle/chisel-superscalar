# Repository Guidelines

## Required at the Start of Every Task
Read [docs/NAMING.md](docs/NAMING.md) before editing this repository. These BOOM-inspired naming and readability rules apply repository-wide to new or modified owned RTL and tests, regardless of terminal, editor, agent, or working subdirectory. Follow them for bug fixes and feature work as well as refactors; an older local spelling is not a reason to introduce a new naming exception. Preserve the external ABI and inherited API exceptions documented there. Keep tool-specific instruction files as pointers to this file and the canonical naming document, rather than maintaining competing conventions.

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
Use the BOOM-inspired conventions in [docs/NAMING.md](docs/NAMING.md): 2-space indentation, grouped imports, PascalCase for types, snake_case for hardware signals and Bundle fields, and lowerCamelCase for Scala configuration parameters and construction helpers. Hardware-valued accessors follow signal naming (`is_br`); external APIs and inherited names retain their required spelling. Use stage prefixes such as `s1_valid`, and preserve the distinction between full `*_ptr` values and entry `*_idx` values. Keep package paths aligned with the hardware block being changed. Files use the main type name (`IFU.scala`, `ICache.scala`, `BusyTable.scala`); keep file renames separate from functional changes. No root formatter is wired into Mill, so keep diffs minimal and match surrounding formatting. When renaming hardware, synchronize tests and tools that consume emitted RTL names; do not rewrite historical generated output.

## Testing Guidelines
Add new tests under the matching package path in `src/test/scala/` and suffix test files with `Test`. Prefer narrow `testOnly` runs while iterating, then finish with `mill superscalar.test`. For simulator-facing or memory-system changes, record the exact Difftest or workload command used for validation.

## Commit & Pull Request Guidelines
Recent commits follow a Conventional Commit style with scopes, such as `feat(frontend): pass the test_branch_comprehensive`. Keep commits narrowly scoped to one subsystem. PRs should summarize the affected pipeline stages, list the verification commands you ran, link related issues, and include waveforms or trace snippets only when they materially help review.
