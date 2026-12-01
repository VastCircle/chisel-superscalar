#!/usr/bin/env python3
"""Run existing RV64UI/UM ELF tests through the U280 FPGA DiffTest host."""

import argparse
import ctypes
import json
import mmap
import os
from pathlib import Path
import re
import signal
import subprocess
import time


ROOT = Path(__file__).resolve().parents[3]
TARGET_BDF = "0000:21:00.0"


def validate_device(device_id):
    """Reject stale XDMA indices before opening a device or touching reset."""
    device = Path(f"/sys/class/xdma/xdma{device_id}_user/device")
    if not device.exists():
        raise RuntimeError(f"XDMA {device_id} user BAR is unavailable for {TARGET_BDF}")
    actual_bdf = device.resolve().name
    if actual_bdf != TARGET_BDF:
        raise RuntimeError(f"XDMA {device_id} belongs to {actual_bdf}; target is {TARGET_BDF}")
    if not Path(f"/dev/xdma{device_id}_bypass").exists():
        raise RuntimeError(f"{TARGET_BDF} has no XDMA bypass BAR; load the DiffTest bitstream first")


def resolve_device(device_id=None):
    if device_id is None:
        for device in sorted(Path("/sys/class/xdma").glob("xdma*_user")):
            if (device / "device").resolve().name == TARGET_BDF:
                device_id = int(device.name[4:-5])
                break
        else:
            raise RuntimeError(f"No XDMA user BAR found for target {TARGET_BDF}")
    validate_device(device_id)
    return device_id


class DrainComplete(Exception):
    pass


def prepare_device(device_id):
    """Reset the CPU while draining its old stream, then reset the converter.

    Do not reset the stream converter first: draining it also lets the gated
    CPU clock advance enough for the CPU reset synchronizer to assert reset.
    XDMA read() ignores O_NONBLOCK, so cancel a quiet read with SIGALRM.
    """
    validate_device(device_id)
    # XDMA opens the C2H channel exclusively. Claim it before touching GPIO
    # so an existing reader causes EBUSY without resetting its running core.
    cfd = os.open(f"/dev/xdma{device_id}_c2h_0", os.O_RDONLY)
    fd = None
    try:
        fd = os.open(f"/dev/xdma{device_id}_user", os.O_RDWR | os.O_SYNC)
        chunks = []
        with mmap.mmap(fd, 4096, flags=mmap.MAP_SHARED,
                       prot=mmap.PROT_READ | mmap.PROT_WRITE) as regs:
            gpio = ctypes.c_uint32.from_buffer(regs)
            try:
                gpio.value = 1
                if gpio.value != 1:
                    raise RuntimeError("CPU reset GPIO readback failed")
                time.sleep(0.01)

                def end_drain(signum, frame):
                    raise DrainComplete()

                previous = signal.signal(signal.SIGALRM, end_drain)
                deadline = time.monotonic() + 3
                try:
                    while time.monotonic() < deadline:
                        signal.setitimer(signal.ITIMER_REAL, 0.2)
                        data = os.read(cfd, 16384)
                        signal.setitimer(signal.ITIMER_REAL, 0)
                        if not data:
                            break
                        chunks.append({"bytes": len(data), "first_byte": data[0]})
                    else:
                        raise RuntimeError("C2H did not become quiet under CPU reset")
                except DrainComplete:
                    pass
                finally:
                    signal.setitimer(signal.ITIMER_REAL, 0)
                    signal.signal(signal.SIGALRM, previous)
                gpio.value = 3
                if gpio.value != 3:
                    raise RuntimeError("CPU/C2H reset GPIO readback failed")
                time.sleep(0.005)
            finally:
                del gpio
        return chunks
    finally:
        os.close(cfd)
        if fd is not None:
            os.close(fd)


def clear_ddr_window(device_id):
    """Initialize the mapped DDR window, including benchmark stacks, to zero."""
    validate_device(device_id)
    size = 1 << 20
    fd = os.open(f"/dev/xdma{device_id}_bypass", os.O_RDWR | os.O_SYNC)
    try:
        with mmap.mmap(fd, size, flags=mmap.MAP_SHARED,
                       prot=mmap.PROT_READ | mmap.PROT_WRITE) as memory:
            memory[:] = bytes(size)
            # Aligned reads drain posted PCIe writes and verify initialization.
            words = (ctypes.c_uint32 * (size // 4)).from_buffer(memory)
            try:
                for index in range(size // 4):
                    if words[index] != 0:
                        raise RuntimeError(f"DDR clear readback failed at 0x{index * 4:x}")
            finally:
                del words
    finally:
        os.close(fd)
    return size


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("tests", nargs="*", help="ELF filenames, e.g. rv64ui-p-add")
    parser.add_argument("--xdma-id", type=int, help="default: detect target PCIe BDF")
    parser.add_argument("--host", type=Path,
                        default=ROOT / "build/u280-difftest/build/fpga-host-isa-ddr")
    parser.add_argument("--reference", type=Path,
                        default=ROOT.parent / "xs-env/NEMU/build-shared/riscv64-nemu-interpreter-so")
    parser.add_argument("--output", type=Path,
                        default=ROOT / "build/u280-difftest/isa-20261126/results")
    parser.add_argument("--max-instrs", type=int, default=500000)
    parser.add_argument("--timeout", type=int, default=30)
    parser.add_argument("--clear-ddr", action="store_true",
                        help="zero and verify the mapped 1 MiB DDR window before each ELF load")
    args = parser.parse_args()
    args.xdma_id = resolve_device(args.xdma_id)
    source = ROOT / "workload/riscv-tests/isa"
    tests = ([source / name for name in args.tests] if args.tests else
             sorted(p for p in source.iterdir()
                    if p.name.startswith(("rv64ui-", "rv64um-"))
                    and p.is_file() and p.open("rb").read(4) == b"\x7fELF"))
    args.output.mkdir(parents=True, exist_ok=True)
    env = os.environ.copy()
    env["DIFFTEST_XDMA_ID"] = str(args.xdma_id)
    results = []
    with (args.output / "summary.tsv").open("w") as summary:
        summary.write("test\tstatus\treturncode\tseconds\tinstructions\tcycles\n")
        try:
            for index, test in enumerate(tests, 1):
                chunks = prepare_device(args.xdma_id)
                cleared_bytes = clear_ddr_window(args.xdma_id) if args.clear_ddr else 0
                log = args.output / (test.name + ".log")
                env["DIFFTEST_XDMA_DUMP"] = str((args.output / (test.name + ".frame.bin")).resolve())
                cmd = ["timeout", "--signal=INT", "--kill-after=3s", str(args.timeout),
                       str(args.host.resolve()), "--diff", str(args.reference.resolve()),
                       "-i", str(test), "--max-instrs", str(args.max_instrs)]
                started = time.monotonic()
                with log.open("w") as stream:
                    process = subprocess.run(cmd, env=env, stdout=stream, stderr=subprocess.STDOUT)
                elapsed = time.monotonic() - started
                output = log.read_text(errors="replace")
                status = "PASS" if ("HIT GOOD TRAP" in output and "FAILED" not in output
                                    and process.returncode == 0) else "FAIL"
                if any(marker in output for marker in ("slot alignment mismatch", "invalid BatchInfo",
                                                       "Refusing to pass malformed", "XDMA C2H read failed")):
                    status = "TRANSPORT_ERROR"
                if process.returncode in (124, 137):
                    status = "TIMEOUT"
                stats = re.search(r"Core-0 instrCnt = (\d+), cycleCnt = (\d+)", output)
                row = {"test": test.name, "status": status, "returncode": process.returncode,
                       "seconds": round(elapsed, 3), "command": cmd, "drained_chunks": chunks,
                       "cleared_ddr_bytes": cleared_bytes,
                       "instructions": int(stats[1]) if stats else None,
                       "cycles": int(stats[2]) if stats else None, "log": str(log)}
                results.append(row)
                summary.write("\t".join(str(row[k]) for k in
                              ("test", "status", "returncode", "seconds", "instructions", "cycles")) + "\n")
                summary.flush()
                (args.output / "results.json").write_text(json.dumps(results, indent=2) + "\n")
                print(f"[{index}/{len(tests)}] {test.name}: {status} ({elapsed:.3f}s)", flush=True)
        finally:
            prepare_device(args.xdma_id)
    counts = {status: sum(r["status"] == status for r in results)
              for status in sorted({r["status"] for r in results})}
    print(json.dumps({"total": len(results), "counts": counts}), flush=True)
    return 0 if all(r["status"] == "PASS" for r in results) else 1


if __name__ == "__main__":
    raise SystemExit(main())
