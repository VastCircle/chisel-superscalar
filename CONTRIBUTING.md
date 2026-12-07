# Contributing

Before editing code, read [AGENTS.md](AGENTS.md) and [docs/NAMING.md](docs/NAMING.md).
They apply to all owned RTL and tests, including changes made from a different
terminal, editor, or agent session.

Use BOOM-inspired names: `snake_case` for hardware signals and Bundle fields,
`PascalCase` for types, and `lowerCamelCase` for Scala parameters and construction
helpers. Keep stage prefixes such as `s1_valid`, and distinguish a full queue
`*_ptr` from an entry `*_idx`. The canonical document defines the external ABI
and inherited API exceptions.

When a hardware name changes, synchronize its source consumers, tests, and
tools that read generated RTL names. Keep behavioral changes separate from
mechanical naming changes. Consult [the migration record](docs/NAMING-MIGRATION.md)
when comparing older traces or scripts.

Use Mill and the validation commands in [AGENTS.md](AGENTS.md). Record existing
test failures separately from regressions introduced by a change.

`AGENTS.md`, `CLAUDE.md`, `.cursor/rules/repository.mdc`, and
`.github/copilot-instructions.md` are repository entry points for development
tools. The naming policy lives in `docs/NAMING.md`; update that shared source
instead of creating a different convention for an individual tool.
