# MMIO commit-data regression

`mmio_commit_waw.S` repeats the UART TXDATA poll and character output sequence
512 times. A UART load to `a5` can retire in the same four-wide group as a
younger `andi` writing `a5`. Difftest must pass the load's own result to
`skip_one`, rather than the architectural `a5` value after the entire group.
The following shift makes an incorrect skipped value observable in `a3`.

Build and run from the repository root (use the local NEMU shared library):

```sh
mkdir -p build/mmio-commit-waw
TMPDIR="$PWD/build/mmio-commit-waw" riscv64-unknown-elf-gcc \
  -march=rv64imac -mabi=lp64 -nostdlib -nostartfiles \
  -T src/test/resources/superscalar/coremark/mmio_commit.ld \
  src/test/resources/superscalar/coremark/mmio_commit_waw.S \
  -o build/mmio-commit-waw/mmio_commit_waw.riscv
make soc-collateral-vcs-emu STORAGE=sram \
  SOC_COLLATERAL_SRAM_TECH=tsmc28 CORE_CONFIG=mega SOC_DIFFTEST_CONFIG=B
build/soc/collateral-build/simv \
  +workload="$PWD/build/mmio-commit-waw/mmio_commit_waw.riscv" \
  +diff="$REF_SO" +max-cycles=100000 +notimingcheck +uart_tx=0 \
  > build/mmio-commit-waw/vcs.log 2>&1
```

Expect exactly 512 `G` characters, `HIT GOOD TRAP`, and no Difftest failure.
Check the log as well as the process status: VCS can exit with status zero
after the Difftest endpoint calls `$fatal`.

`mmio_commit_waw_nonzero.S` complements this test by reading TXCTRL (value 1),
checking the dependent shift against `1 << 32`, and overwriting `a5` afterward.
Build it with the same linker script; expect `HIT GOOD TRAP` and no Difftest
failure. The explicit linker script keeps the first loadable segment at
`0x80000000`, as required by this simulator's ELF loader.

The core exports per-lane `DiffCommitData` using the committing physical
destination. A one-cycle RF read plus one probe delay matches the existing
two-cycle commit-event delay. `DiffInstrCommit` also uses the configured
physical register count, including Mega's 128 registers.
