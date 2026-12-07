# SBuffer timing regression

This directed VCS test uses the generated SBuffer and the actual TSMC28 SRAM
models. Artifacts and compiler scratch files belong under `build/`.

The timing repair separates replay/eviction selection from SRAM access,
registers physical SRAM writes and byte enables, precomputes forwarding CAM
results, and moves byte-mask selection before the existing forwarding response
register. LSU/LoadUnit merge data by byte without feeding overall hit reductions
back into the data mux. Backend registers fence drain completion before
publishing fence completion or invalidations.

Behavior changes to account for when comparing traces:

- Ordinary eviction uses round-robin selection instead of maximum age. The
  coherence timeout and replay priority are retained. Replay entries remain
  inflight until completion, preventing younger same-block stores from passing.
- Eviction has a registered preselection before its synchronous SRAM read.
- An accepted enqueue queues its physical SRAM write for the next cycle;
  consecutive writes are accepted, while reads observe single-port ownership.
- A new cacheable load waits for forwarding CAM precomputation in its first S1
  cycle. `lookup_start` is independent of `req.valid`, since LoadUnit generates
  that valid from joined ready. Once accepted, the response is still next cycle.
- Successful completion releases younger same-block waiters through a register.
- Fence completion/invalidations occur one cycle after recording store drain.

Run main-source compilation, regenerate collateral, then use a fresh build
directory for each directed run:

```sh
mill compileAll
make -C test/sbuffer_tb generate
make -C test/sbuffer_tb test \
  BUILD_DIR="$PWD/build/sbuffer-replay-check-$(date +%Y%m%d-%H%M%S)"
```

The 18 self-checking cases cover replay expiry/restart, stale selections,
completion and immediate slot reuse, same-block ordering, write/read conflicts,
DCache backpressure, active-over-inflight forwarding, reset, virtual aliases,
all scalar widths at the line boundary, sparse masks, invalid enqueue payloads,
and simultaneous completion/allocation. Failure uses `$fatal`; success ends in
`PASS SBufferReplayTest: 18 cases`.

Verified on 2026-11-04 with fresh VCS + TSMC28 + NEMU:

| Test | Result |
|------|--------|
| Directed SBuffer | 18/18 PASS |
| Virtual scalar load/store ISA | 11/11 PASS |
| rv64ui-v-ld_st | GOOD TRAP 0x410c; 31,016 cycles |
| rv64ui-p-fence_i | GOOD TRAP 0x80000280; 4,134 cycles |
| rv64ui-v-fence_i, including sfence.vma | GOOD TRAP 0x2b7c; 18,283 cycles |
| qsort | GOOD TRAP 0x800024da; 231,535 instructions / 1,158,042 cycles |
| mill compileAll | PASS |

Full ScalaTest remains blocked by 39 previously recorded legacy test compilation
errors. These directed and system results do not claim full ScalaTest success.

The exact qsort command used, from
`build/sbuffer-setup-closure-20261104/fullvcs-v7/runs/qsort`, was:

```sh
REPO_ROOT=$(git rev-parse --show-toplevel)
NEMU_HOME=${NEMU_HOME:-"$REPO_ROOT/../xs-env/NEMU"}
"$REPO_ROOT/build/sbuffer-setup-closure-20261104/fullvcs-v7/simv" \
  "+workload=$REPO_ROOT/workload/riscv-tests/benchmarks/qsort.riscv" \
  "+diff=$NEMU_HOME/build-shared/riscv64-nemu-interpreter-so" \
  +max-cycles=3000000 +notimingcheck +uart_tx=0
```

Exact commands, cwd, logs, and binary hashes for the completed runs are retained
locally in `build/sbuffer-setup-closure-20261104/verification-v7.json` and
`fullvcs-v7/binary-manifest.json`. Use a freshly compiled binary when validating
subsequent RTL changes.

The fresh full-from-RTL DC run, followed by an independent final-DDC audit, is
`build/dc_core_tsmc28/dc_runs/sbuffer-setup-closure-v7-full-w2024-20261104/`:

| Setup scope | Checks | Negative | Minimum slack |
|-------------|-------:|---------:|--------------:|
| SBuffer internal registers and SRAM | 6,440 | 0 | +1.02556 ps |
| Paths through SBuffer outputs | 2,244 | 0 | +71.9107 ps |
| SRAM input subset | 4,644 | 0 | +48.3321 ps |

Constraints remain 1.0 ns clock / 0.05 ns setup uncertainty, original TSMC28 SS
standard-cell and SRAM libraries, without adding false/multicycle exceptions.
The run prioritizes SBuffer endpoints (weight 8) and through-output paths
(weight 4); no incremental pass was needed and the optional area-only postpass
was omitted. Precompile and audit register collections use
`filter_collection [all_registers -data_pins] "full_name =~ ${sbuffer}/*"`,
avoiding mapped `/D` names that miss unmapped register inputs before compile.
The run-local Tcl scripts and frozen input hashes remain with these reports.

The worst SBuffer path is StoreQueue commit_ptr to SBuffer ptag/vtag register D.
Its +1.02556 ps synthesis margin is small and does not establish post-route
closure. Global core setup still fails at -228.0 ps WNS; hold closure is not
claimed. Mapping audit found zero unmapped cells/latches and six SBuffer SRAM
macros. See `audit_summary.json`, `setup_audit_worst.rpt`,
`boundary_audit_worst.rpt`, and `qor.rpt` in the run directory.
