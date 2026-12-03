# U280 baseline performance mode

The performance-capable wrapper preserves the two-lane baseline processor,
StaticIssueQueue, caches and external DDR interface. Verification mode retains
the existing DiffTest clock gate. Performance mode overrides that gate while
the diagnostic stream remains unconsumed; its queue cannot stall the CPU.

Mode changes are accepted only while the actual processor reset is held.
Default mode is verification. Existing GPIO reset bits and host commands retain
their meaning; the performance request and mailbox selector use previously
unused output bits. No CPU reset/clock control is taken from the host result
reader's readiness.

## Control BAR protocol

The user BAR still contains a native AXI GPIO, now with two channels:

| Offset | Direction | Meaning |
|---|---|---|
| `0x00` | R/W | GPIO outputs: bit0 CPU reset, bit1 C2H converter reset, bit2 performance request, bits31:16 mailbox word selector |
| `0x08` | Read | GPIO2 input: selected mailbox word |

Write/read back GPIO before reading the data channel twice. This covers the
one-reference-clock synchronous console RAM read latency. Preserve low control
bits when selecting another word. Effective mode must be acknowledged before
reset release; an ignored live request is not an effective mode change.

| Selector | Result |
|---|---|
| `0x0000` | Magic `0x55325031` (`U2P1`, ABI v1) |
| `0x0001` | bit0 effective performance mode, bit1 EOT done, bit2 log overflow, bit3 CPU reset, bit4 original DiffTest clock enable |
| `0x0002` | Captured console byte count |
| `0x0003` | Console capacity, normally 4096 bytes |
| `0x0004..5` | Frozen CPU cycles from reset release through EOT, low/high |
| `0x0006..7` | Frozen free-running reference cycles through synchronized EOT |
| `0x0008..9` | Reference counter for progress diagnostics |
| `0x000a` | Configured reference frequency, 50,000,000 Hz |
| `0x0100..` | Packed console words, little-endian bytes |

The CPU writes the log through the already exported accepted-UART-write tap.
The log is independent of DiffTest packets and never creates backpressure.
ASCII EOT (`0x04`) freezes the log and counters, and is not included in the log.
Overflow saturates the write pointer and sets an explicit error; EOT still
completes, but software must reject that result. Reset clears metadata, not RAM.
The byte count crosses through a registered Gray pointer and two synchronizer
stages. Completion and overflow have separate two-stage synchronizers. Snapshot
data is exposed only after synchronized completion, when the CPU-side snapshot
and RAM are stable.

## Workload and run

Build separate performance-runtime ELFs without modifying CoreMark algorithms:

```sh
bash tools/u280/difftest/build_perf_coremark.sh 1 build/perf-coremark-smoke
bash tools/u280/difftest/build_perf_coremark.sh 1000 build/perf-coremark-1000
```

The copied bare-metal port uses the cycle CSR and 50 MHz timer conversion. It
also records instret around the cycle snapshots (including measurement
overhead), prints that delta and the exit code outside the benchmark timing,
and emits EOT after all console output. The XS exit instruction is retained.
The original CoreMark sources and the ordinary runtime are unchanged.

After programming the performance-capable image:

```sh
python3 tools/u280/difftest/run_perf.py \
  build/perf-coremark-1000/coremark.bare.riscv \
  --iterations 1000 --output build/perf-coremark-run
```

The runner validates BDF `0000:21:00.0` and discovers its current XDMA index. It
claims C2H exclusively before control changes, checks mailbox identity, resets
and drains stale state, and loads/verifies the complete low 1 MiB DDR window.
It then holds C2H open **without issuing reads**, releases the CPU in performance
mode, and polls only control BAR status. Results are read after EOT. Cleanup
returns the target to reset and verification mode. Device modes are not changed.

A score is rejected on missing completion, CRC/exit failure, overflow, wrong
iteration count, a duration warning (except explicit functional smoke), or
evidence that CPU clocks stopped. Independent reference and CPU snapshots must
differ by at most eight clocks, allowing for completion synchronization.
Report raw cycles, instret, compiler options, frequency and host timing. Results
from an image with failing setup/hold timing are not performance signoff.

## Verification

```sh
make -C test/u280_perf_tb test lint
python3 -m unittest discover -s tools/u280/difftest/tests -v
python3 test/u280_perf_tb/check_wrapper.py \
  --simtop build/u280-difftest-redirect-fix-20261201/rtl/SimTop.sv \
  --out build/u280-perf-mailbox-test/wrapper
```

The wrapper integration uses an interface-only SimTop stub to exercise real
platform wiring and permanent stream backpressure; it is not a core simulation.
FPGA validation additionally requires a newly generated bitstream, smoke CRC
checks in both modes and the independent clock-continuity measurement.
