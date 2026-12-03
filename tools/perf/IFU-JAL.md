# IFU direct-JAL correction

The frontend now repairs a missing or wrong **direct JAL** prediction after RVC
assembly/expansion in F3. `C.J` is covered through expansion. Generic JALR target
calculation and architectural register writeback remain in the backend.

## Data and recovery contract

`JalPredictionChecker` selects the first valid, non-faulting JAL on the predicted
path. It respects an earlier taken prediction or exception, computes no
register-dependent target, and uses the target from the existing `BranchDecode`.
The JAL remains in the outgoing instruction packet; younger instructions are
removed from its mask. Its taken/target metadata is corrected before IBuffer.

The corrected packet is combinationally derived from held F3 registers, so it
remains stable during IBuffer backpressure. A correction is issued only on the
packet's actual admission (`f3_fire`). The same admission supplies the FTQ
writeback; it is not a delayed pulse unrelated to consumer readiness.

The correction carries the instruction's original full FTQ pointer and parcel
offset. FTQ retains that entry, discards younger allocations and begins target
allocation at `owner + 1`, preserving pointer wrap. It redirects BPU and cancels
younger ICache work. IFU locally flushes F0/F1/F2, invalidates pending halves,
advances its response epoch and rejects stale incoming responses. It keeps the
corrected F3 packet and older IBuffer/backend instructions. This path does not
create a ROB flush or flush the entire instruction buffer.

Backend redirects and fence.i suppress an overlapping IFU correction. A
frontend correction also blocks younger BPU allocations/overrides in that cycle.
The FTQ checks that the corrected instruction still owns an allocated entry.

## Cross-block ownership

A 32-bit JAL beginning in the last parcel is assembled using the next response,
but still belongs to the older FTQ entry. Its actual instruction PC and saved
offset are used for target calculation and recovery. An incomplete trailing
instruction now keeps the old entry's last completion bit clear until the upper
half is assembled and the instruction retires. Earlier complete instructions
cannot prematurely free that FTQ entry.

## Measurement semantics

The optional simulation counter scope `ifu` adds seven events:

| Event | Meaning |
|---|---|
| `jal_instructions` | Direct JALs in admitted F3 packets |
| `jal_corrections` | Admission-triggered frontend corrections |
| `jal_missing_predictions` | Admitted JALs originally marked not taken |
| `jal_wrong_targets` | Admitted JALs originally taken with a different target |
| `jal_correct_predictions` | Admitted JALs with correct incoming taken/target |
| `cut_younger_slots` | Removed valid instruction slots at admission |
| `s3_stall_cycles` | Valid F3 packets blocked by IBuffer |

The parser checks both JAL event partitions. New binaries emit 65 event keys;
older 57-key logs remain supported. This includes one `bpu_control` event for
predictor training-port stalls. IFU JAL events are admission events, not retired
JAL counts: an older branch may subsequently squash admitted work.

Since backend micro-ops now carry the corrected prediction, BRU resolution
accuracy is **after IFU repair**. The report explicitly labels that stage and
separately reports the incoming direct-JAL prediction accuracy at IFU. A lower
backend mispredict rate must not be presented as an improved initial BTB result.
This change does not fix the independently identified BTB jump-output or
training hazards documented in `BPU-AUDIT-20261201.md`.

## Reproduce validation

```sh
mill -i superscalar.frontendTest.test
python3 -m unittest discover -s tools/perf -p 'test_*.py' -v

out="$PWD/build/ifu-jal-check"
mkdir -p "$out/design"
NOOP_HOME="$out/design" mill -i superscalar.runMain top.GenerateSocSimTop \
  --storage sram --core-config baseline --difftest-config B --perf-counters \
  --target-dir "$out/design"
bash tools/perf/build_vcs.sh "$out/design"
riscv64-unknown-elf-gcc -march=rv64imac -mabi=lp64 -mcmodel=medany \
  -nostdlib -nostartfiles -Wl,--no-relax \
  -T workload/riscv-coremark/riscv64-baremetal/link.ld \
  tools/perf/jal_smoke.S -o "$out/jal_smoke.elf"
python3 tools/perf/run_vcs.py --simv "$out/design/build/simv" \
  --image "$out/jal_smoke.elf" \
  --reference ../xs-env/NEMU/build-shared/riscv64-nemu-interpreter-so \
  --output "$out/run" --max-cycles 500000 --timeout 300
python3 tools/perf/analyze_vcs_counters.py "$out/run/sim.log" \
  --counter-log "$out/run/counters.log" --run-metadata "$out/run/run.json" \
  --json "$out/run/report.json"
```

The native smoke checks link values, an older taken branch versus a younger JAL,
a not-taken branch before a JAL, compressed and cross-block jumps, backward
loops and a far direct target. It prints `JAL_SMOKE PASS` and must end in GOOD
TRAP with active NEMU comparison. The standard `rv64ui-p-jal`, `rv64ui-p-jalr`
and `rv64uc-p-rvc` images are separate compatibility checks; they have no UART
performance window and are validated functionally rather than inventing one.

Artifacts for the initial implementation are in `build/ifu-jal-20261201/`:
source/ELF/RTL/simulator hashes, exact run commands, native logs and reports.
The initial 32-test frontend suite, mega eight-slot checker and forty-entry
mega FTQ wrap check pass (34 unique frontend checks). Native JAL smoke and unchanged cold/hot cache calibration pass active
NEMU, GOOD TRAP and all 64 counter checks. Compatibility and longer benchmark
results are retained in `regression-summary.json` and individual run files.
The new-version CoreMark comparison runs independently with frozen tools;
`coremark-status.json` records its actual state and points to its final report.

The checker adds combinational work to F3, not a new architectural pipeline
stage. Functional RTL simulation does not establish physical timing closure.
Existing frozen FPGA builds and older CoreMark runs were not regenerated,
stopped or programmed as part of this implementation.
