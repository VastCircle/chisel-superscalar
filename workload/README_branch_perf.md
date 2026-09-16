# Branch Prediction Performance Workload

Build the repeatable branch stream:

```sh
make -C workload test_branch_perf
```

This is a bare-metal microbenchmark for the non-SoC `emu` target. For Linux,
use the `soc-emu` flow described below instead.

```sh
source env.sh
./build/verilator-compile/emu \
  -i workload/test_branch_perf.bin \
  --diff "$REF_SO" \
  --force-dump-result
```

The emulator terminal prints both `[DIFFTEST_PERF]` counters and one
`[BPU_PERF]` summary.  This is the same terminal session that runs NEMU through
Difftest; NEMU itself cannot inspect microarchitectural BPU state inside the
DUT.

The workload ends itself after the five measurement phases. It writes `0` to
`a0` and executes the core's XiangShan-style `TRAP` instruction
(`0x0000006b`). The ROB reports this only when the instruction commits, so
Difftest terminates with a normal good trap and `--force-dump-result` prints
the final counters. This custom instruction is for bare-metal simulation only;
it is not a Linux syscall or an architectural RISC-V application ABI.

## SoC Bare-Metal Branch Test

The same microbenchmark can run through the SoC BootROM and `soc-emu`:

```sh
source env.sh
make soc-emu EMU_TRACE=none -j2
./build/soc/build/verilator-compile/emu \
  -i workload/test_branch_perf.bin \
  --diff "$REF_SO" \
  --force-dump-result -- +uart_tx=0
```

The SoC BootROM still contributes a small startup prefix, but no instruction
limit is needed. The same committed `TRAP` ends the emulator with `HIT GOOD
TRAP` after all five phases, independent of the precise BootROM or final commit
group instruction count.

## Linux SoC Flow

Build and run the Linux payload through the SoC emulator. Do not use `-I` as a
measurement boundary: Linux does not have a fixed instruction count.

```sh
source env.sh
make soc-emu EMU_TRACE=none -j2
./build/soc/build/verilator-compile/emu \
  -i /absolute/path/to/fw_payload.bin \
  --diff "$REF_SO" \
  -W <warmup-commits> \
  --force-dump-result -- +uart_tx=0
```

`-W` is `--warmup-instr`: when that number of committed instructions is
reached, the emulator dumps the boot counters once and clears them. The final
`--force-dump-result` dump then reports only the interval after warmup. End the
Linux workload normally, or stop the emulator after the workload with `Ctrl-C`;
both paths print the final counter dump.

The default payload path after `make linux-payload` is
`workload/opensbi-1.4-superscalar/build/platform/generic/firmware/fw_payload.bin`.
Choose `warmup-commits` after Linux reaches a stable point before the workload;
it is a global committed-instruction count from reset, not a workload limit.

Key counters:

- `bpu_prediction_requests`: BPU fetch-block prediction requests, not a branch count.
- `bpu_s1_taken_predictions`: stage-1 fetch blocks predicted to redirect.
- `bpu_s2_overrides`: stage-2 prediction changes the stage-1 redirect decision.
- `bpu_cfi_resolved`: all BRU-resolved conditional branches, JALs, and JALRs.
- `bpu_conditional_resolved`: BRU-resolved conditional branches only.
- `bpu_direction_mispredicts`: wrong taken/not-taken outcome.
- `bpu_target_mispredicts`: wrong target after the direction is correct and taken.
- `bpu_total_mispredicts`: a direction or target misprediction.
- `bpu_correct_predictions`: resolved control-flow instructions without a misprediction.

`cfi_accuracy_x100` and `conditional_direction_accuracy_x100` are percentages
multiplied by 100: for example, `9875` means `98.75%`.  Use only the BRU
resolved counters for accuracy; frontend request counters measure predictor
traffic and have a different denominator.

The workload has five phases: mostly-taken loop, always-not-taken branch,
alternating branch, `T,T,T,N` branch, and repeated JAL/JALR call-return pairs.
It is a regression metric, so compare runs using the same workload binary and
configuration.
