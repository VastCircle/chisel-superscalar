# Detailed simulation counters

Enable these observations with `top.GenerateSocSimTop --perf-counters`. They
use the same `(start, stop]` UART window as the existing counters. The new
observer state is generated only when that option is enabled. It does not
drive ready, valid, allocation, issue, redirect, or architectural HPM CSRs.

Use the existing `run_vcs.py` and `analyze_vcs_counters.py` workflow. For the
Verilator emulator, put Verilog plusargs after `--`, for example:

```sh
emu -i coremark.bare.riscv --diff "$REF_SO" --max-cycles 10000000 -- +uart_tx=0
```

## Implemented scopes

| Scope | Unit and sampling |
|---|---|
| `rename_dispatch` | Rename stage-1 lane slots before output-valid gating; each slot has one primary reason |
| `iq_int_detail`, `iq_mem_detail` | Resident entry-cycles, distinct accepted entries, operand wakeup transitions |
| `hist_iq_*_detail_{resident,ready,accepted}` | One count-distribution sample per CPU cycle |
| `pipeline_integrity` | Retirement ownership, complete-stage coverage, unknown/cancelled/post-retirement events, overlapping allocations |
| `pipeline_{alu,bru,load}` | Committed instruction cohorts and CPU cycles waiting at the ROB head |
| `hist_pipeline_{alu,bru,load}_*` | One latency sample per complete committed instruction; multiple retirement lanes count separately |
| `load_attempt` | Executed attempts and replay results, including speculative/repeated work |
| `hist_load_attempt_*` | Latency of each accepted LoadUnit attempt |

New scopes are optional for older logs, but every field of a present scope is
required. Unknown fields and inconsistent partitions fail analysis.

## Rename and issue reasons

`reason_accepted_slots + reason_empty_slots + all other reason_*_slots` equals
`total_slots`, which is rename width times CPU window cycles. `offered_slots`
counts resident `t1_valids`, while `reason_accepted_slots` counts `t1_fires`.
The order is accepted, empty, redirect, recovery/walk, older lane, no physical register, ROB
allocation, INT/MEM/other IQ, LDQ, SQ, unique serialization, other.

This is fixed-priority attribution. Raw conditions can overlap and the chosen
reason is not necessarily the only limiting resource. ROB capacity and the
ROB idle/previous-walk allocation gate are separate reasons. Snapshot
capacity does not stall this implementation and remains a separate statistic.

Each IQ resident entry belongs to exactly one state: flushed, operands not
ready, no eligible port, not selected, selected/downstream blocked, accepted.
Their entry-cycle counts sum to resident entry-cycles. These are **not CPU
stall cycles** and the analyzer does not convert them to CPU-stall fractions.
ALU/BRU/Load/MGU resident entries are also split into ready and waiting.

Store-address/data counters use `agenReady`/`dgenReady` and their actual
acceptance signals. One acceptance may complete both store portions. The
existing per-port FU-mask counters retain their earlier semantics.

`srcN_wb_wakeups` and `srcN_fast_wakeups` count not-ready to ready transitions
on live resident entries. WB wins on simultaneous matching fast/WB broadcasts;
the additional overlap counter counts that intersection. They do not count
enqueue-cycle wakeups or already-ready broadcast hits. They count operands,
not unique instructions or cycles saved.

## Instruction timeline

`PipelineTimeline` tracks full ROB pointers from actual allocation through
retirement. Redirect kills clear the matching live interval; allocation resets
the previous physical slot's timestamps and wins over its old bookkeeping.
Only events matching a live owner can update the record. PC is not an identity.

| Stage | Actual observed boundary |
|---|---|
| enqueue | Dispatch allocation to ROB and IQ |
| ready | First resident IQ cycle with issue readiness, including eligible fast wakeup |
| selected | First valid offer from IQ selection |
| iq_accept | First IQ→IssueBuffer handshake |
| rf_accept | First DataPath output handshake carrying RF/bypass operands |
| exu_accept | First execution-unit request handshake, including AGU for loads |
| result | First result on Backend's `robWbReqs`, before its final completion register |
| completion | First `completedWbReqs` notification to ROB |
| retire | Non-walk ROB commit |

The eight adjacent intervals and enqueue→retire total have a shared cohort.
Their sums must agree. Same-cycle boundaries produce zero latency. For BRU,
`result` is the unit's exposed registered writeback, not its private
combinational comparison. For Load, `execute` includes the path from AGU
acceptance through LSU and any replays to the final result; it is not an AGU
ALU delay. First observations do not represent each replay attempt; the
separate LoadUnit attempt histograms cover that view.

`head_state_N_cycles` identifies the first boundary not yet observed while the
matching ROB head is valid, unexecuted, idle, and not redirecting:

| N | Waiting region |
|---|---|
| 0 | enqueue→ready |
| 1 | ready→selected |
| 2 | selected→IQ acceptance |
| 3 | IQ acceptance→RF/bypass output acceptance |
| 4 | RF output→EXU acceptance |
| 5 | EXU acceptance→result |
| 6 | result→completion |
| 7 | completion already observed; ROB state not yet marked executed |
| 8 | no live matching observer owner |

These state counts qualify on ROB-head execution wait. They do not include
cycles after execution while waiting to retire, or empty/walk/redirect cycles.

The timestamp timer runs continuously and is not cleared at a window marker.
Commit-in-window samples can have been allocated before the window;
`born_in_window` reports the complete subset allocated in the same active
window. No-stage/invalid-order samples reduce coverage rather than acquiring
invented timestamps. Timestamps are 32-bit modular, with valid lifetimes
limited to less than 2^31 cycles. Global unmatched-owner and allocation-overlap
events invalidate the measurement in the analyzer. An explicitly redirect-killed
owner leaves a cancellation tombstone until that full pointer is allocated again;
its late observations are rejected and counted separately by stage. A never-known
owner remains an integrity error. Retirement also leaves a terminal identity and
FU class: Store AGEN can complete the ROB while DGEN remains in flight. These
post-retirement observations are counted by stage and original class, and cannot
modify a committed sample. The counters expose post-retirement work in other
classes as diagnostics rather than assuming it is legitimate store work.
Different-generation late events cannot update
a live record; interfaces carrying an identical fully wrapped ROB tag
still rely on the core's no-stale-completion contract.

## Load attempts and distributions

`attempts = first_issue + replay_issue` at S0 acceptance. Replay results are
split by the local `LoadReplayCauses` IDs 0 through 7. S2 full-forward,
partial-forward and hit-without-forward are separate observations, not a
complete disjoint classification of every attempt. This first implementation
does not distinguish SQ bytes from SBuffer bytes after their joined response.

Attempt latency starts on S0 acceptance and ends on S1, S2, S3 transfer or
normal writeback, respectively. Timestamp ownership follows the actual stage
handshakes under backpressure; a replay starts a new attempt.

Every histogram includes samples, sum, max, sum_overflow and bins. Latency bins
are `[0,1)`, `[1,2)`, `[2,4)`, …, `[256,512)`, `[512,infinity)`. The final bin
does not clamp the sum or maximum. Occupancy and accepted-width distributions
use integer bins including zero and full width/capacity. The analyzer checks
sample partitions, bin bounds, cohort counts, segment sums and zero overflow;
zero samples produce an unavailable mean.

## Remaining design items

The full roadmap is in [COUNTER-DESIGN.md](COUNTER-DESIGN.md). Producer-type
dependency matrices, actual DataPath bypass data provenance, frontend bubble
reason propagation, generation-qualified redirect-to-resume latency, and
predictor-bank update traces are follow-up instrumentation. This implementation
does not claim those measurements or infer their results from the new totals.
