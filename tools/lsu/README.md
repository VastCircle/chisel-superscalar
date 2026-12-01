# LSU boundary regression

Run from the repository root; no FPGA or sudo is used:

```bash
python3 tools/lsu/run_regression.py
```

The default run executes the focused LSU suites, separate DCache regressions,
and the existing MEM register-read tests. New tests use compiled Verilator.
`build/` contains exact commands, source hashes, seeds, test logs, coverage
counts, and the last 80 transactions. Each output directory belongs to one run.
Program/data generation and integration timing use separate RNGs. Use
`--timing-seed 123` to change timing while retaining the same program/data seed;
use `--waves` to save VCD when reproducing a failure.

```bash
python3 tools/lsu/run_regression.py --new-only \
  --seeds 0x5a17,0x10203040,0x6d656d,0xdeadbeef \
  --cycles 1200 --episodes 24 --output build/lsu-my-run
```

`LSUBoundaryIntegrationTest` connects the real MEM forward/reserve slice,
StoreUnit, LoadUnit, SQ, and LQ. A scalar instruction-order byte overlay checks
every load result; every store drain is checked in order. Directed runs require
all SQ index/generation × scalar-width combinations to actually wait for store
data. Other cases exercise full-SQ equal indices, redirected sleeping loads,
LQ reuse and full capacity, randomly stalled cache tag/data ports and writeback,
denied cache reads, and a 40-cycle writeback stall. A late-address case verifies
RAW recovery metadata, discards a speculative cache result, and reexecutes the
load against its older store. Every episode restores service and requires all
surviving loads and stores to finish without duplicates.

The integration model supplies an identity TLB and a fixed-word hit cache.
Stores stay in SQ while loads execute, then drain to a checked output; this is
not a full LSU/cache/memory coherence test. Existing DCache suites exercise
replacement, dirty eviction/refill, load replay, and writeback backpressure
separately. MMU faults, PTW, MMIO, atomics, SBuffer forwarding and full-core
issue/retirement are outside this integration harness.

`StoreQueueLifecycleTest` uses independent scalar age numbers and a byte model
through repeated queue wrap, sparse multi-lane allocation, address/data arrival
in either order, same-edge forwarding/data updates/drains, in-order commits,
backpressure, suffix redirects and slot reuse. Each seed ends with a fair drain
and checks that all capacity is recovered. Required scenario counters must be
nonzero; successful execution alone is insufficient.

The focused `lsuBoundaryTest` target explicitly lists maintained suites because
the broad legacy test collection contains obsolete interfaces. Compilation of
the full repository test target remains a separate known issue.

## Production LSU, SBuffer, MMU and MMIO

```bash
python3 tools/lsu/run_regression.py --system --output build/lsu-system-run
```

This separate campaign instantiates the actual production `LSU` (including
SBuffer, DCache, Uncache and LoadQueueUncacheBuffer) and production `MMU`
(three DTLB ports, TLB/PTW, PMP/PMA checks and the PTW memory bridge).
The child observation wrapper only exposes existing signals; it does not
replace or gate their datapath connections. The external TileLink RAM/device
manager is modeled by the test. It supplies coherent line grants, consumes
GrantAck, accepts dirty releases, honors byte masks, and introduces bounded
ready/response delays. Physical RAM contents and architectural memory are
separate byte maps so a dirty cache write cannot silently update the reference
RAM. No FPGA or host XDMA operation occurs.

Both register and SRAM array configurations are exercised. Scenarios include
store visibility while its cache refill is blocked, SQ/SBuffer byte-priority
merging, dirty same-set eviction, MMIO commit/ROB-head/response ordering and
all scalar widths, pre-issue MMIO cancellation, real Sv39 three-level walks,
load/store retry after translation refill, SFENCE remapping, page/alignment/PMP
faults, and translated MMIO. Denied MMIO must complete as an exception without
producing a device transaction. System scenario seeds are fixed and printed
in the logs; `--seeds`/`--episodes`/`--cycles` select the separate boundary
campaign, not this system suite.

For a targeted replay with VCD:

```bash
python3 tools/lsu/run_regression.py --system --storage reg \
  --test-filter 'PMP faults' --waves --output build/lsu-system-fault-replay
```

The suite is an LSU subsystem check with a test-driven allocation/retirement
interface. It does not run the complete CPU/ISA reference, inject interrupts,
test multi-core coherence/probes, exhaust all legal bus schedules, or establish
Linux boot success. Atomic instructions and PTW A/D-bit update policy require
additional dedicated tests. PMA/PMP/TLB timing unit tests run after the system
suite; the obsolete broad test target remains separate.
