# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Project Overview

This is a **2-way superscalar out-of-order RISC-V processor** implemented in Chisel 6. The design features a decoupled frontend/backend architecture with sophisticated memory subsystem including non-blocking data cache, store buffer, and load/store queues.

## Common Commands

### Building and Compilation

```bash
# Compile Chisel code
sbt compile

# Run all tests
sbt test

# Run specific test
sbt "testOnly superscalar.CoreTest"

# Generate Verilog for synthesis
sbt "runMain superscalar.GenerateVerilog"

# Generate Verilog for simulation (with SimDRAM and UART)
sbt "runMain superscalar.GenerateVerilogSim"

# Clean build artifacts
sbt clean
make clean
```

### Simulation

```bash
# Build and run simulation (one command)
./build_and_sim.sh sim/test_programs/hello.hex

# Manual build process
sbt "runMain superscalar.GenerateVerilogSim"
cd sim
make
./build/simulation test_programs/hello.hex

# Run with waveform generation
./build/simulation test_programs/hello.hex -w

# Frontend testing with NEMU backend
cd sim
make -f Makefile.frontend run-nemu
```

### Difftest Integration

```bash
# Generate SimTop Verilog for Difftest
mill superscalar.runMain top.GenerateSimTop --target-dir build

# Build Difftest simulator with Verilator
make emu
```

### Code Formatting

```bash
sbt scalafmtAll
```

## High-Level Architecture

### Pipeline Overview

```
Frontend (Decoupled)          Backend (Out-of-Order)
┌─────────────────────┐      ┌──────────────────────────────────────┐
│ BPU → FTQ → IFU     │      │ Decode → Rename → Dispatch → Issue  │
│       ↓             │──→ │   ↓       ↓        ↓         ↓      │
│    ICache → IBuffer │      │ Execute → Writeback → ROB → Commit  │
└─────────────────────┘      └──────────────────────────────────────┘
                                      ↓
                             ┌────────────────────┐
                             │   Memory Subsystem │
                             │ LQ → SQ → SBuffer  │
                             │        ↓           │
                             │      DCache        │
                             └────────────────────┘
```

### Key Components

#### Frontend (`srcla/superscalar/frontend/`)
- **BPU (Branch Prediction Unit)**: Predicts branches using uBTB and rBTB
- **FTQ (Fetch Target Queue)**: 16-entry circular queue decoupling BPU from IFU
- **IFU (Instruction Fetch Unit)**: 4-stage pipeline (F0→F1→F2→F3), fetches 4 instructions/cycle
- **ICache**: Instruction cache
- **IBuffer**: 32-entry decoupling buffer to backend

#### Backend (`src/main/scala/superscalar/backend/`)
- **Decode**: 2-way decode, translates instructions to MicroOps
- **Rename**: 2-cycle pipeline with MapTable, FreeList, BusyTable (32 logical → 128 physical registers)
- **Dispatch**: 2-way dispatch, routes to issue queues, allocates ROB/LQ/SQ entries
- **Issue Queues**:
  - IQ_MEM (16 entries, 1-way issue) for loads/stores
  - IQ_INT (16 entries, 3-way issue) for ALU/BRU operations
- **DataPath**: Centralized register file with bypass network
- **Execution Units**: 2 ALUs, 1 BRU, 1 AGU (all 1-cycle latency)
- **ROB (Reorder Buffer)**: 32 entries, 2-way commit, ensures in-order commit

#### Memory Subsystem (`src/main/scala/superscalar/lsu/`)
- **LoadQueue**: 8 entries, handles load replay and memory ordering
- **StoreQueue**: 8 entries, buffers uncommitted stores, provides store-to-load forwarding
- **SBuffer (Store Buffer)**: 4 entries, holds committed stores, coalesces writes
- **LoadUnit/StoreUnit**: Execute memory operations
- **DCache (Non-Blocking)**: Set-associative cache with multiple pipelines:
  - LoadPipe (2 pipes) for load hits
  - MainPipe for stores/refills/writebacks
  - MissQueue (8 MSHRs) for outstanding misses
  - WritebackQueue for dirty evictions
  - ProbeQueue for coherence

### Critical Data Structures

#### MicroOp (`src/main/scala/superscalar/backend/micro-op.scala`)
Central data structure flowing through the pipeline containing:
- PC, instruction encoding
- Physical register numbers (prs1, prs2, prs3, pdst)
- Logical register numbers (lrs1, lrs2, lrs3, ldst)
- ROB index, FTQ pointer, LQ/SQ indices
- Function unit codes, immediate values
- Ready bits for source operands
- Branch prediction metadata

#### Circular Queue Pattern
Used extensively (ROB, FTQ, LoadQueue, StoreQueue):
- Includes flag bit to distinguish full from empty
- Helper functions for pointer arithmetic and distance calculation

### Configuration (`src/main/scala/superscalar/Config.scala`)
Key parameters:
- **Superscalar width**: 2-way (fetchWidth=4, decodeWidth=2, issueWidth=2, commitWidth=2)
- **Queue sizes**: ROB=32, IQ=16, LQ=8, SQ=8, FTQ=16, IBuffer=32
- **Register file**: 32 logical, 128 physical registers
- **Memory**: 128MB SimDRAM at 0x80000000, UART at 0x10000000

## Important Design Patterns

### Decoupled Interfaces
Heavy use of `Decoupled` (valid/ready handshaking) throughout the pipeline for backpressure handling.

### Bypass Networks
- DataPath implements bypass from writeback stage to avoid RAW hazards
- DCache implements bypass for data arrays for same-cycle read-after-write

### Store Splitting
Stores issue in two parts:
1. **AGEN (Address Generation)**: Computes address, updates StoreQueue
2. **DGEN (Data Generation)**: Provides data when ready

### Compacting Issue Queues
Issue queues shift entries to fill holes, maintaining dense allocation for efficient wakeup/select.

### Difftest Integration
Extensive verification infrastructure:
- Exports architectural state (registers, PC, commits)
- Tracks instruction commits, exceptions, traps
- Enables co-simulation with NEMU reference model

## Memory Map

```
0x80000000 - 0x87FFFFFF    DRAM (128MB, SimDRAM)
0x10000000                 UART TX register
0x10000004      UART status register
```

## Testing

### Unit Tests
Located in `src/test/scala/superscalar/`. Run with:
```bash
sbt test
sbt "testOnly <TestClassName>"
```

### Simulation Tests
Test programs in `sim/test_programs/`:
- `hello.hex`: UART output test
- Various assembly/binary programs

### Difftest Verification
The processor integrates with Difftest for co-simulation against NEMU reference model. ROB exports architectural state for cycle-accurate verification.

## File Organization

```
src/main/scala/superscalar/
├── Core.scala                    # Top-level core integration
├── Config.scala                  # Configuration parameters
├── frontend/                     # Frontend modules
│   ├── BPU.scala                # Branch prediction
│   ├── FTQ.scala                # Fetch target queue
│   ├── IFU.scala                # Instruction fetch unit
│   ├── IBuffer.scala            # Instruction buffer
│   └── icache.scala             # Instruction cache
├── backend/                      # Backend modules
│   ├── Decode.scala             # Instruction decode
│   ├── Rename.scala             # Register renaming
│   ├── dispatch.scala           # Dispatch logic
│   ├── issue.scala              # Issue queues
│   ├── DataPath.scala    Register file & bypass
│   ├── Rob.scala                # Reorder buffer
│   ├── micro-op.scala           # MicroOp definition
│   └── exu/                     # Execution units
│       ├── AluUnit.scala
│       ├── BruUnit.scala
│       └── AguUnit.scala
└── lsu/                          # Load-store unit
    ├── LSU.scala                # LSU top-level
    ├── LoadQueue.scala          # Load queue
    ├── StoreQueue.scala         # Store queue
    ├── SBuffer.scala            # Store buffer
    ├── LoadUnit.scala           # Load execution
    ├── StoreUnit.scala          # Store execution
    └── dcache/                  # Data cache
        ├── NonBlockingDCache.scala
        ├── MissQueue.scala
        └── WritebackQueue.scala
```

## Common Development Tasks

### Adding a New Instruction
1. Update decode tables in `Decode.scala`
2. Add function unit code if needed in `micro-op.scala`
3. Implement execution logic in appropriate unit (ALU/BRU/LSU)
4. Add test case in `src/test/scala/`

### Modifying Pipeline Width
Update parameters in `Config.scala`:
- `decodeWidth`, `dispatchWidth`, `issueWidth`, `commitWidth`
- Adjust issue queue sizes and execution unit counts accordingly

### Adding Debug Output
Use Chisel `printf` with conditional enable:
```scala
when(io.debug_enable) {
  printf("Debug: value=%d\n", someSignal)
}
```

### Working with Store Operations
Remember the two-phase store execution:
1. StoreUnit executes AGEN, writes address to StoreQueue
2. Later, data becomes ready and updates StoreQueue
3. On commit, store moves from StoreQueue to SBuffer
4. SBuffer eventually writes to DCache

### Memory Ordering
- LoadQueue checks StoreQueue for RAW violations
- StoreQueue provides store-to-load forwarding
- SBuffer provides additional forwarding for committed stores
- Loads may replay if ordering violation detected

## Known Issues and Current Status

See `doc/STATUS.md` for current development status and known issues.

The processor successfully compiles and simulates. Frontend and backend are functional with Difftest integration for verification.
