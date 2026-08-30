# Superscalar Generator Shim

This directory is a Chipyard-friendly wrapper around the in-repo superscalar core integration.

It does not reimplement the core. It re-exports the already validated Rocket-Chip style glue from:

- `src/main/scala/superscalar/tile`
- `src/main/scala/superscalar/subsystem`
- `src/main/scala/superscalar/system`

## Purpose

Use this directory when you want a standalone `generators/superscalar` module shape that is easier to transplant into a Chipyard tree.

## Current entry points

- `superscalar.generator.system.SuperscalarBringupConfig`
- `superscalar.generator.system.ExampleSuperscalarSystem`
- `superscalar.generator.system.ExampleSuperscalarSystemTestHarness`
- `superscalar.generator.system.GenerateExampleSuperscalarSystem`
- `superscalar.generator.system.GenerateExampleSuperscalarSystemTestHarness`

## Self-contained export path

Use the Chipyard `1.13.0` helper scripts in `chipyard-1.13.0/`.

If you vendor Chipyard inside this repository at `generators/chipyard`, you can install directly into that tree with:

```bash
./generators/superscalar/chipyard-1.13.0/install-into-local-chipyard.sh
```

After you update the repository-root sources, refresh the vendored Chipyard copy with:

```bash
./generators/superscalar/chipyard-1.13.0/sync-into-local-chipyard.sh
# or: make chipyard-sync
```

This sync treats the repository root as the source of truth and overwrites the managed
paths under `generators/chipyard/generators/superscalar`.

If you want a standalone exported generator repository instead, run:

```bash
./generators/superscalar/chipyard-1.13.0/export-standalone.sh /path/to/superscalar-chipyard
```

Without an explicit destination, `export-standalone.sh` now prefers `generators/chipyard/generators/superscalar` when `generators/chipyard` exists.

The export copies:

- `src/main/scala/superscalar/**`
- `Utility/src/main/scala/utility/**`
- `src/main/scala/soc/bus/tilelink/SSTileLink.scala`
- `src/main/scala/soc/bus/tilelink/TLMasterBundleBridge.scala`
- `generators/superscalar/src/main/scala/superscalar/generator/system/**`

It intentionally does not copy the current repository's standalone `SimTop` or Difftest RAM fabric.

## Expected migration flow

1. Put Chipyard `1.13.0` under `generators/chipyard`.
2. Run the local install helper above, or export manually into `generators/chipyard/generators/superscalar`.
3. Hook the new generator module into Chipyard `1.13.0` build/config files using the snippets under `chipyard-1.13.0/`.
4. Start from a 1-core bring-up config and replace the example wrappers with Chipyard top-level integration.

## Known limitations

- Interrupt/debug/PTW/VM semantics are still bring-up level inside the core.
- Physical address assumptions are still inherited from the current superscalar core.
- The wrapper is meant to make migration easier, not to replace a full Chipyard generator package yet.
