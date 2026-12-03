# Remaining branch-prediction performance issues, 2026-12-02

This is a post-IFU-JAL status. Existing GShare and IFU-JAL fixes are included;
SRAM predictor-port arbitration has since been implemented and tested; the
CoreMark run below is in progress, so its new stall/performance impact is not
yet measured.

## What the latest measurement says

| Post-IFU-JAL CoreMark 1 window | Count |
|---|---:|
| Retired instructions / cycles | 367557 / 1042599 |
| IPC | 0.35254 |
| Conditional direction correct / resolved | 45839 / 77541 = 59.116% |
| Correct CFI / resolved CFI | 56592 / 98033 = 57.727% |
| Direction / target / total mispredicts | 40400 / 1041 / 41441 |
| Incoming direct-JAL predictions correct | 0 / 31689 |
| Direct-JAL frontend corrections | 31689 / 31689 |
| ICache tag queries hit | 506909 / 507143 = 99.954% |
| DCache loads hit | 67688 / 67695 = 99.990% |
| DCache store-line lookups hit | 5000 / 5009 = 99.820% |

Compared with the same CoreMark-1 ELF before IFU correction, the UART window
fell from 1084340 to 1042599 cycles (-3.85%); IPC rose from 0.33897 to 0.35254
(+4.00%). Both runs passed NEMU, CRC and counter validation. The workload reports
zero CoreMark seconds and a minimum-duration warning in this VCS setup, so these
are diagnostic comparisons, not official CoreMark scores. They do not establish
an FPGA/DDR speedup.

The IFU repair succeeded, but initial direct-JAL prediction remains completely
absent. Cache query rates are very high, so the measured first-order opportunity
is control-flow handling and predictor training, not D-cache miss reduction.

## Confirmed outstanding issues, ordered by confidence and leverage

### 1. SRAM port conflicts turn an unavailable prediction into not-taken

**Mitigated in the current RTL, with directed validation; integrated workload
impact is pending.** BPU now defers accepting a new fetch block while the SRAM
GShare write is active and while the delayed L1BTB write is active. In-flight
S1/S2 tokens continue to drain. After each physical write finishes, the held
start/next-PC request is accepted once. Register-array predictor configurations
do not stall.

The new `bpu_control.prediction_port_stall_cycles` counter records arbitration
cycles. The parser reports its fraction of window cycles. Old 57/64-key logs
remain valid because this scope is optional.

In SRAM mode, committed GShare/L1BTB training owns a single read/write port.
Their read responses are invalidated on that cycle, but predictor wrappers
continue to report ready. BPU then treats the incomplete S2 result as an
authoritative fall-through and can overwrite a taken S1 prediction.

The paired integrated BPU test isolated this before the fix: the trained
taken-path control passed without update overlap; the same path became
not-taken during training overlap. It now tests adjacent training updates: in
SRAM mode the request is deferred across both GShare write cycles and the
delayed L1BTB write, then the original PC's taken prediction reaches S2. The
register mode accepts immediately. Both tests pass.

The newly added port-stall counter measures arbitration frequency, but cannot
assign prior mispredicts to this cause. Do not claim it explains a fraction of
CoreMark's previous 41441 redirects.

Best fix: carry a real valid/ready contract from the SRAM lookup and hold the
matching FTQ PC/GHR token until both BTB and direction reads complete. A simpler
fallback must preserve an available taken S1 result on an incomplete S2 cycle,
while still allowing a completed BTB miss to correct a false positive.

### 2. GShare trains from stale whole-row snapshots

GShare receives prediction-time counter vectors in `meta`, computes one new
counter from that old vector, and writes the full row. Two pending updates from
the same row/slot lose an increment (0→1→1 rather than 0→1→2). A later update
for another slot can write old zeroes over a previously trained slot. Both
behaviors were reproduced in SRAM-directed tests.

Add per-bank write masks so an update cannot clobber other slots; that alone is
not sufficient for two pending updates to the same slot. Same-row/same-slot
updates need forwarding or ordered read-modify-write using the current stored
counter. Track colliding updates and the distribution of overwritten rows.

### 3. FTQ sends at most one committed CFI training update per cycle

`FTQ.scala` folds all commit lanes into one `commitUpdate` register. A directed
two-lane retirement test presents two resolved conditional branches and sees
only one PC on `io.toBpu.update`. With baseline commit width 2 and mega width 4,
this throws away training/GHR information whenever multiple eligible branches
commit together.

Use a small ordered update queue or a multi-update interface with defined
predictor-port arbitration. Queue overflow, redirect interaction and full-queue
backpressure need explicit tests. Measure dropped/queued updates and commit
lane occupancy before estimating workload impact.

### 4. Both BTBs erase sibling branch metadata on a later slot update

The FTQ producer updates one retiring conditional CFI (`br_mask` is one hot),
while uBTB/L1BTB rebuild the descriptor for every slot in that fetch block.
Training a second branch in the same block invalidates the first one. Both
predictors reproduced this in direct unit tests.

Make the contract explicit: merge the selected slot for an existing matching
tag, but clear the old row on replacement. Preserve each branch's type, target
and direction state independently; test same-block replacement and wrap/alias
cases.

### 5. BTB targets use an unaligned request PC as the block base

BTB training stores `target - (aligned_block_pc + slot_offset)`. The response
adds the stored offset to the raw request PC plus slot offset. When a redirect
starts fetch at block+2, the tested prediction is target+2. Both uBTB and L1BTB
reproduced it. IFU catches direct-JAL target errors, but it does not repair
conditional branch targets; those remain backend redirects.

Use the aligned fetch-row base consistently or store the absolute target. Add
tests for every parcel start, a branch later in the row, JALR alignment and a
cross-block instruction. Compare the new target against the actual instruction
PC, not just the request PC.

### 6. No initial BTB prediction for JAL/JALR

Both BTB output paths gate valid on `is_br`; their training logic records JAL
and JALR metadata, but neither can return those entries as predictions. The
new IFU checker masks the direct-JAL penalty after fetch, which is why the
functional workload passes; 0/31689 incoming JAL predictions show the predictor
itself is still untrained for direct jumps. Generic returns/indirect JALR are
not covered by the direct-JAL checker and still depend on backend resolution.

Next performance step: return trained JAL/JALR targets from the BTB. Add a RAS
for calls/returns with push/pop correction on backend resolution; use a separate
indirect-target table for other JALR. Keep IFU JAL correction as a safety net and
count initial prediction separately from frontend repair and backend redirect.

### 7. No active stage-three PHT

Configuration defaults say `bpuUsePHT=true` and `bpuEnableStage3=true`, but
`PredictorFactory` has its stage-three creator commented out. The generated BPU
contains uBTB, L1BTB and GShare, but no third-stage PHT. This is a real
configuration/documentation mismatch and missing potential capacity, not by
itself proof that adding a PHT raises accuracy; the SRAM hazards above should
be repaired first.

## Lower-confidence interface risk

An isolated BPU test found that S2 valid payload is not held stable when a
generic downstream consumer stalls. In the current FTQ integration S2-ready is
normally withdrawn around backend redirect, and that same redirect flushes the
predictor stage. No whole-core case has demonstrated a corrupt accepted
payload, so classify this as an interface-contract risk until a non-flush
integrated stall is constructed.

## Measurement caveats and next experiments

- BRU prediction events are resolution/writeback-stage counters. Later-squashed
  work can have been resolved; they are not committed-branch accuracy.
- IFU JAL counters are admitted F3 packets, also not retired JALs.
- After IFU repair, CFI accuracy is explicitly *after* that repair. Compare the
  separate IFU incoming-JAL counter for BTB quality.
- Do not infer the exact count of JALR failures by subtracting IFU JAL events
  from BRU CFI events; the populations/stages differ.
- Add counters for GShare/L1BTB dropped reads, repeated-index training hazards,
  FTQ update backlog, BTB slot replacement, and JALR RAS/BTB hits.
- Re-run a reproducible branch-heavy workload with warm-cache repeated loops,
  taken/not-taken transitions, two branches per fetch row, aliased GShare PCs,
  simultaneous commits, cold/warm direct jumps and returns.
- The full CoreMark-10 results presently available are from the post-GShare,
  pre-IFU snapshot. Run 10 iterations on the IFU-repair RTL before extrapolating
  the single-iteration 4% diagnostic change.
