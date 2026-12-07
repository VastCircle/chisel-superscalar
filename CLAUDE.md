# Repository instructions for Claude Code

Read the shared repository instructions and canonical naming policy before
editing code:

@AGENTS.md
@docs/NAMING.md

These rules apply in every terminal and agent session. Preserve the documented
external ABI and inherited API exceptions; do not infer a competing convention
from historical source files or generated output.

Use [README.md](README.md) and [CONTRIBUTING.md](CONTRIBUTING.md) for the repository
entry points. Use `build.sc` for current tool versions and
`src/main/scala/superscalar/common/Config.scala` plus
`src/main/scala/superscalar/backend/BackendParams.scala` for the selected core
configuration. Prefer those sources to fixed width, queue-size, or version
claims copied into agent documentation.

Use Mill for Scala/Chisel work. When changing emitted hardware names, synchronize
the corresponding tests, debug tools, waveform references, and SRAM collateral
consumers as required by `docs/NAMING.md`.
