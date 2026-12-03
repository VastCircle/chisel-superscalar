# Committed GShare accuracy and prediction adoption

Use `--perf-counters` with `top.GenerateSocSimTop` to enable these optional
simulation counters. They do not change architectural HPM CSR behavior or
predictor policy, capacity, ready/valid, update arbitration, or fetch masks.
The hardware-memory generator currently rejects this simulation option.

The existing `bpu.conditional_direction_correct / conditional_resolved` counts
BRU/WB resolution events, including operations that may be squashed later. It
compares the actual outcome with `uop.pred_taken`, after frontend processing.
It is not standalone GShare accuracy.

## Native counters

`bpu_commit` keeps a passive S2 snapshot for each FTQ allocation. A new S1
allocation invalidates the previous snapshot. At retirement, full FTQ pointer,
aligned PC, and slot validity must match. Missing snapshots are counted rather
than silently treated as not-taken predictions.

| Counter or ratio | Meaning |
|---|---|
| `conditional_with_snapshot / conditional_commits` | Raw-prediction coverage on committed conditional branches |
| `raw_direction_correct / conditional_with_snapshot` | Original GShare direction accuracy, before BTB and fetch selection |
| `s2_direction_correct / conditional_with_snapshot` | S2 first-taken selection accuracy, before any IFU repair |
| `raw_correct_s2_wrong` | Raw GShare was right but S2 selection was wrong |
| `raw_wrong_s2_correct` | S2 filtering happened to correct a raw direction error |
| `raw_correct_taken_btb_miss` | Correct taken prediction lost because BTB missed |
| `raw_correct_taken_type_miss` | BTB hit but did not classify the slot as conditional |
| `raw_correct_taken_fetch_masked` | Valid conditional BTB hit, but fetch mask excluded the slot |
| `raw_correct_taken_not_selected` | Valid unmasked branch was not the selected taken CFI |
| `other_adoption_losses` | Remaining raw-correct/S2-wrong cases |
| `conditional_training_selected / conditional_commits` | Fraction selected by the existing single-CFI commit-update arbitration |
| `conditional_training_omitted` | Committed conditional branches not selected that cycle |
| `multi_cfi_commit_cycles` | Cycles with more than one resolved CFI retiring |

The five adoption-loss categories partition `raw_correct_s2_wrong`.
`conditional_training_selected + conditional_training_omitted` equals
`conditional_commits`. The counter parser validates these identities.

`bpu_training` counts actual FTQ update pulses, including conditional pulses.
`bpu_gshare` counts accepted PHT reads, actual conditional training writes, and
write-bypass hits. These pipeline stages have different latency: a training
operation crossing a window boundary can appear in different windows at each
stage. Compare each stage with its own event timestamps, not strict cross-stage
equality within an arbitrary window.

## Detailed passive tracing

The trace tool copies an already emitted design, checks its generated-signal
contract, and adds simulation-only monitors. The source design is not modified.
Removing the marked monitor blocks reproduces the source Verilog byte for
byte. Trace output is gated by a plusarg and goes into separate files.

```sh
out="$PWD/build/gshare-analysis"
NOOP_HOME="$out/design" mill -i superscalar.runMain top.GenerateSocSimTop \
  --storage sram --core-config baseline --difftest-config B --perf-counters \
  --target-dir "$out/design"
python3 tools/perf/instrument_bpu_trace.py \
  --source "$out/design" --output "$out/trace-design"
bash tools/perf/build_vcs.sh "$out/trace-design"
python3 tools/perf/run_vcs.py \
  --simv "$out/trace-design/build/simv" --image "$image" \
  --reference "$reference" --output "$out/run" \
  --max-cycles 10000000 --timeout 3600 --bpu-trace
python3 tools/perf/analyze_vcs_counters.py "$out/run/sim.log" \
  --counter-log "$out/run/counters.log" --run-metadata "$out/run/run.json" \
  --coremark-iterations 1 --json "$out/run/counter-analysis.json"
riscv64-unknown-elf-objdump -d "$image" > "$out/disassembly.txt"
python3 tools/perf/analyze_bpu_trace.py \
  --trace "$out/run/branch-trace" \
  --schema "$out/trace-design/bpu-trace-schema.json" \
  --counters "$out/run/counter-analysis.json" \
  --disassembly "$out/disassembly.txt" --json "$out/run/branch-analysis.json"
```

Tracing currently supports the emitted four-parcel fetch configuration; it
records actual PHT dimensions and FTQ pointer width. It checks query/S1/S2
identity and history, SRAM read values against preceding writes, prediction
MSBs, BRU/ROB identity and outcomes, FTQ saved metadata, delayed PHT training,
and every committed/native counter. Stale row bases and writes overwriting
another bank's newer counter are reported separately from transport errors.

Instruction traces may contain an **expanded** 32-bit representation of an
original RVC instruction. Obtain original instruction length from the exact
hashed workload ELF disassembly, not the low bits of the uop instruction.
The report includes hot PCs, slot breakdown and masked losses by ELF length.

The native FTQ shadow is intentionally bounded by the real FTQ lifetime. The
trace also retains the original query associated with each BRU/ROB operation.
If an FTQ slot is reused before a surviving branch commits, native coverage
can fall while the retained trace still identifies its original prediction.
Both denominators are reported. Replaced training metadata and wrong PHT
indices are DUT findings, not trace parse errors. `valid` certifies measurement,
functional and counter integrity; inspect `predictor_contracts_valid` and
`predictor_contract_violations` separately before claiming predictor correctness.

`--iteration-call-pc` optionally identifies a disassembly-verified call site
executed once per CoreMark loop iteration. Prologue is iteration 0. Do not
guess the address for a different ELF. `--partial` never produces a validated
result; only a complete trace with a passing functional/counter report can pass.

## Software comparisons

The analyzer compares bimodal and GShare tables using committed `(PC, taken)`
sequences. Models explicitly vary table size, branch versus fetch-block
history, and all versus selected training. The actual-index model reuses the
RTL prediction-time hash but serializes updates at commit.

These models use oracle resolved history and immediate serialized updates;
they omit speculation, recovery, predictor pipeline delay and BTB gating.
They are diagnostic references, not exact RTL models or guaranteed accuracy
upper bounds. Hardware cold/warm behavior must be measured across actual
iterations, not claimed from replaying an identical trace alone.

Capacity sweeps include fixed 10-bit-history 1/4/16 KiB tables. Separate
variants increase both table capacity and history length; do not attribute
their differences to capacity alone.

Focused checks:

```sh
mill -i superscalar.performanceTest.test
python3 -m unittest discover -s tools/perf -p 'test_*.py' -v
```

## FTQ and IFU contract repairs (2026-12-02)

`FtqCommitTracker` records completion per parcel and per full FTQ generation.
A second writeback for a split instruction merges into the older entry; it
cannot complete that entry's still-pending prefix. Walks are excluded.
Committed CFI records stay in the FTQ until each record has passed through
the scalar predictor update port and the synchronous metadata read has
been consumed. This retains simultaneous ROB commits without an overflow
FIFO or a change to predictor table capacity.

Raw GShare direction bits travel with each ICache request/response. IFU
uses them only after assembly and predecode identify a complete conditional
branch. The saved-half path retains the older instruction's direction and
full owner. Direct-CFI correction computes the signed PC-relative target,
cuts younger slots, and obeys backend redirect, exception and stall priority.
`ifu_branch` counters separately report conditional candidate/correction
partitions. An S2 fetch-mask loss can now be rescued later by IFU; an S2
mask-loss counter alone is not evidence that the committed uop still lost
the prediction. Use actual committed uop direction accuracy for that claim.

Committed history consumes every real resolved conditional ROB lane in
program order, independently of delayed table training. Redirect recovery
uses the original entry's checkpoint plus its retained conditional prefix,
with same-cycle IFU writeback and real-commit bypasses. Flush-itself excludes
the replayed instruction. Replays allocate the following FTQ entry, retaining
the original entry's surviving prefix and metadata.

Generated designs with `FtqCommitTracker` carry trace schema
`training_mode=retained_cfi`. Their analyzer queues all committed CFIs and
checks the scalar drain order. Old schemas retain the original first-CFI
arbitration semantics for reproducible before/after comparison.
