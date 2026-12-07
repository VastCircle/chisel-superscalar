# Baseline simulation performance analysis

For the XiangShan-based audit and proposed finer stall attribution, instruction
latencies, histograms, and wakeup/bypass measurements, see
[COUNTER-DESIGN.md](COUNTER-DESIGN.md). That document distinguishes the existing
counters from instrumentation that still needs implementation.

The implemented first set of precise Rename/IQ reasons, committed pipeline
latencies, and Load attempt distributions is documented in
[DETAILED-COUNTERS.md](DETAILED-COUNTERS.md).

For committed raw-GShare accuracy, frontend adoption, training coverage, and
passive branch traces, see [BPU-ACCURACY.md](BPU-ACCURACY.md).

The implemented direct-JAL frontend repair and its counter semantics are
documented in [IFU-JAL.md](IFU-JAL.md). With that path enabled, backend CFI
accuracy is measured after IFU repair; the optional `ifu` counters retain the
incoming direct-JAL prediction quality separately.

Collect branch/cache events in RTL simulation before paying for a new FPGA
build. The optional counters do not change architectural HPM CSR reads or
predictor/cache handshakes. `--perf-counters` defaults off and is rejected with
`--hardware-memory` (the FPGA wrapper).

## Generate and build

Use a new directory for each functional RTL revision. Do not overwrite inputs
to another running simulator or FPGA build.

```sh
out="$PWD/build/performance-baseline"
mkdir -p "$out/design"
NOOP_HOME="$out/design" mill -i superscalar.runMain top.GenerateSocSimTop \
  --storage sram --core-config baseline --difftest-config B --perf-counters \
  --target-dir "$out/design"
bash tools/perf/build_vcs.sh "$out/design"

VCS_PERF_MARKERS=1 bash tools/u280/difftest/build_perf_coremark.sh 1 "$out/coremark-1"
VCS_PERF_MARKERS=1 bash tools/u280/difftest/build_perf_coremark.sh 10 "$out/coremark-10"
```

The build wrapper keeps DiffTest's delayed step at **1ns/1ps** precision, using
an additional Makefile under the output directory. At 1ns/1ns, the endpoint's
`#0.1` becomes zero and may sample its step latch before the NBA update. Loading
NEMU is insufficient proof that comparison is running: require the first
commit / `Difftest enabled` message and a successful termination.

The memory model here is `SimDifftestAXIMem`, with `WITH_DRAMSIM3=0`. Cycle
counts characterize this simulation configuration; they do not measure FPGA
DDR latency or establish a physical clock frequency.

## Run and report

For a capacity-only experiment, `--core-config baseline-ftq32` uses all baseline
parameters with `ftqSize = 32` instead of 16. Generate into a separate directory
and reuse the same workload ELF, memory model and DiffTest reference to compare
IPC, FTQ-full stalls and frontend-empty cycles. Prediction/training timing can
change when capacity changes, so compare predictor accuracy as well.

The `three-wide` profile widens decode, rename, dispatch and commit to three
instructions while retaining two ALUs and the current single LSU channel. Its
ROB is 96 entries, LDQ/STQ are 24 entries, and the integer issue queue has five
ports for two ALUs, BRU, CSR and MGU. `large` is an alias for `three-wide`.

For a fetch-width experiment, `--core-config three-wide-fetch8` keeps every
three-wide backend/queue parameter and changes only `fetchWidth=8`,
`bankWidth=8` and `fetchBytes=16`. Fetch width counts 16-bit instruction parcels,
so this doubles a fetch block from 8 to 16 bytes; decode and commit stay at
three instructions per cycle. Prediction-table geometry and update timing
can change with the fetch-block organization, so compare committed prediction
accuracy and stalls as well as IPC.

```sh
python3 tools/perf/run_vcs.py \
  --simv "$out/design/build/simv" \
  --image "$out/coremark-1/coremark.bare.riscv" \
  --reference ../xs-env/NEMU/build-shared/riscv64-nemu-interpreter-so \
  --output "$out/runs/coremark-1" --max-cycles 10000000 --timeout 7200

python3 tools/perf/analyze_vcs_counters.py "$out/runs/coremark-1/sim.log" \
  --counter-log "$out/runs/coremark-1/counters.log" \
  --run-metadata "$out/runs/coremark-1/run.json" --coremark-iterations 1 \
  --json "$out/runs/coremark-1/report.json"
```

The runner retains exact commands, SHA-256 hashes, wall time and exit status.
It refuses to overwrite a run. It separates UART/stdout and Chisel/stderr:
merging these independently buffered streams can splice UART output into a
counter record. No wave dumping is enabled by default. Increase both cycle and
wall limits for longer workloads; simulation may take many minutes per
CoreMark iteration.

The report requires all counter fields, consistent partitions, complete windows,
active DiffTest and GOOD TRAP. For CoreMark 1/10 it additionally checks iteration
count, exit code and known CRCs. The standard minimum-ten-second warning is
allowed for these **diagnostic short runs**, not for an official score. A failed
or incomplete run keeps raw observations but does not pass validation. No score
is certified by this tool.

## Window and event contract

UART STX (`0x02`) starts a window, and ETX (`0x03`) ends it. The counted interval
is `(start, stop]`: exclude the start acceptance cycle, include the stop cycle.
Nested starts and stray stops are ignored with explicit warnings. A terminal
dump during a window is marked partial (`complete=0`). Normal UART logging and
CoreMark setup/output remain outside the window. Records are associated by ID;
simulator scheduling can print counters before the corresponding window line.

CoreMark's separate `Total ticks` cycle-CSR interval is narrower than the UART
window, which also includes wrapper/marker/fence/snapshot overhead. Use the
window's retired instructions with the window's cycles, not `Total ticks`.

| Metric | Numerator / denominator | Interpretation |
|---|---|---|
| IPC | retired instructions / window cycles | Two retirement lanes in baseline |
| Conditional direction accuracy | conditional direction correct / conditional resolved | BRU resolution/writeback, not retired-branch accuracy |
| CFI prediction accuracy | correct direction and target / CFI resolved | Includes conditional branches and jumps |
| WB mispredict MPKI | 1000 × total mispredicts / retired instructions | Resolution events divided by retired work |
| ICache tag query hit rate | tag hits / classified queries | Translated, non-faulting, non-flushed queries |
| DCache load tag query hit rate | tag hits / classified S2 attempts | Reissued loads count again; MSHR forwarding is separate |
| DCache store tag query hit rate | tag hits / SBuffer line lookup attempts | Not a count of ISA stores |

Resolution-stage events filter current/previous redirect kills, but an operation
resolved earlier can still be squashed later. Wrong-path queries and repeat
attempts may therefore appear in these metrics. A zero denominator produces
`null` / unavailable. Cache-array replays, MSHR forwarding, refill waits,
frontend starvation/backpressure and retirement stalls are also retained. Stall
counters overlap; do not sum them into a 100% breakdown. Transactions crossing
window boundaries mean allocations and refills need not be equal.

The opt-in frontend scopes localize starvation without changing the core's
interfaces. `ibuffer.output_empty` is counted at the same visible output
boundary as `core.frontend_empty_cycles`; `output_blocked` means at least one
valid output lane is held by the backend. `output_refill_bubble` counts accepted
IFU packets arriving while that visible output group is empty. The occupancy
metric is the sum of per-cycle queue occupancy divided by window cycles.

`ifu.f0_fire` through `f3_fire` count stage transfers; the matching `*_stall`
events exclude flushed work. `icache.req_blocked`, `s1_held`, `s2_wait_slot`,
and `s2_wait_fill` identify demand-pipe pressure separately from cache misses.
`ftq.no_entry` means the IFU cursor caught the BPU cursor (with same-cycle
bypass excluded), while `ftq.ifu_req_blocked` means an entry was offered but IFU
could not accept it. `ftq.full` is the FTQ allocation condition, and
`ftq.bpu_s1_blocked` counts cycles a valid BPU stage-1 result cannot transfer.
Full, redirect blackout, BPU blocking, IBuffer empty, and backend backpressure
can overlap; treat them as boundary evidence, not mutually exclusive causes.
`ftq.head_complete`, `training_pending`, and `retire` show whether entries are
waiting for IFU completion, predictor training, or retirement to release FTQ
capacity. These counts also overlap and help identify why the FTQ stays
occupied.

Newer logs split valid BPU S1 stalls into mutually exclusive
`bpu_s1_blocked_full_only`, `bpu_s1_blocked_redirect_only`, and
`bpu_s1_blocked_full_and_redirect`; their sum must equal `bpu_s1_blocked`.
`full_retire_s1_credit_opportunity` counts a valid S1 offer blocked by a full
FTQ on a cycle when the FTQ head retires and redirect gating is clear. It
measures a missed same-cycle allocation credit, not a proposed control change.
Retirement reasons use a fixed priority: redirect/S2 override, incomplete head,
training-valid, update-pending, then retire. For a nonempty FTQ,
`retire_candidate` must equal the sum of those disjoint reasons and `retire`.

## Calibration and checks

`cache_calibration.c` executes two identical windows, each loading the same
aligned 64-byte data line 128 times. Both sums must be 576 and DiffTest must
reach GOOD TRAP. The first window should expose cold misses; the second should
mostly/all hit. Link it with the copied bare-metal port created above:

```sh
riscv64-unknown-elf-gcc -O2 -march=rv64imac -mabi=lp64 -mcmodel=medany \
  -static -std=gnu99 -fno-common -fno-tree-loop-distribute-patterns \
  -fno-builtin-printf -nostdlib -nostartfiles -isystem /usr/include/newlib \
  -I "$out/coremark-1/port" -T "$out/coremark-1/port/link.ld" \
  tools/perf/cache_calibration.c "$out/coremark-1/port/crt.S" \
  "$out/coremark-1/port/syscalls.c" -lgcc -o "$out/cache_calibration.elf"

python3 -m unittest discover -s tools/perf -p 'test_*.py' -v
mill -i superscalar.performanceTest.test
mill -i superscalar.bpuTest.test
```

The counter tests include forced overflow, ignored markers and exact first/last
cycle accounting. The GShare address test trains a nonzero PHT row, then checks
PC/history-hashed reads in both register and SRAM modes with idle update
metadata set to zero. Use scoped BRU/BPU/FTQ/IFU waves to investigate anomalous
prediction rates before changing predictor policy.

SRAM predictor training shares a port with lookup. The opt-in `bpu_control`
scope counts `prediction_port_stall_cycles`: cycles where the next fetch block
is deferred for GShare's current-cycle training write or L1BTB's one-cycle-
delayed write. Include it when comparing memory implementations; older logs may
not contain this optional scope.


## BPU response and training regressions

`mill -i superscalar.bpuTest.test` includes `BpuContractsTest` in register and
SRAM modes. It checks held SRAM response/meta through FTQ stalls and flushes,
training with stale hit/miss metadata, multiple CFIs in one fetch block,
independent per-bank tag selection, cold-way allocation, conditional-only
GShare training, priority selection, and targets queried from mid-block PCs.
The BTB size is unchanged by these fixes.

L1BTB checks tags independently per bank and only writes the trained banks;
an old prediction hit is not used to authorize rewriting an entire row.
Its signed offset remains 13 bits: an out-of-range target is declined rather
than truncated into an apparently valid prediction. The IFU repair path remains
available for direct JAL misses. GShare responses remain valid until consumed
by `stage_fire(2)` or flushed; standalone tests must drive that consumption.
