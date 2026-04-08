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

## Expected migration flow

1. Copy `src/main/scala/superscalar/` core RTL and Rocket-Chip glue into your target repo.
2. Copy this `generators/superscalar/` directory into the target repo.
3. Hook the new generator module into the target build.
4. Start from `SuperscalarBringupConfig` and replace the example system wrappers with Chipyard top-level integration.

## Known limitations

- Interrupt/debug/PTW/VM semantics are still bring-up level inside the core.
- Physical address assumptions are still inherited from the current superscalar core.
- The wrapper is meant to make migration easier, not to replace a full Chipyard generator package yet.
