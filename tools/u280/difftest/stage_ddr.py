#!/usr/bin/env python3
"""Transfer, clear, or read-verify high DDR through a CPU mailbox."""
import argparse
import ctypes
import mmap
import os
from pathlib import Path
import subprocess
import sys
import time

from run_isa import prepare_device, clear_ddr_window, resolve_device

ROOT = Path(__file__).resolve().parents[3]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("image", type=Path, nargs="?")
    parser.add_argument("--address", type=lambda x: int(x, 0), default=0x80200000)
    parser.add_argument("--xdma-id", type=int, help="default: detect target PCIe BDF")
    parser.add_argument("--output", type=Path, default=ROOT / "build/u280-difftest/linux-20261126")
    parser.add_argument("--host", type=Path, default=ROOT / "build/u280-difftest/build/fpga-host-linux-watch")
    parser.add_argument("--readback", type=Path, help="read high DDR into this file without writing that range")
    parser.add_argument("--zero", action="store_true", help="write zeros to the selected DDR range")
    parser.add_argument("--skip-readback", action="store_true",
                        help="write the image without the immediate CPU readback check")
    parser.add_argument("--length", type=int, default=65536)
    args = parser.parse_args()
    if args.readback and args.skip_readback:
        parser.error("--readback and --skip-readback are mutually exclusive")
    if args.zero and (args.image or args.readback):
        parser.error("--zero cannot be combined with an image or --readback")
    args.xdma_id = resolve_device(args.xdma_id)
    out = args.output.resolve()
    out.mkdir(parents=True, exist_ok=True)
    payload = (bytes(args.length) if args.readback or args.zero else args.image.read_bytes() if args.image
               else bytes((i * 73 + i // 257) & 255 for i in range(1 << 20)))
    payload += bytes(-len(payload) % 65536)
    if args.address < 0x80100000 or args.address + len(payload) > 0x90000000:
        raise ValueError("transfer outside the boot test's reserved 256 MiB RAM")
    subprocess.run(["riscv64-unknown-elf-objcopy", "-O", "binary",
                    str(out / "staged-loader.elf"), str(out / "staged-loader.bin")], check=True)
    prepare_device(args.xdma_id)
    clear_ddr_window(args.xdma_id)
    fd = os.open(f"/dev/xdma{args.xdma_id}_bypass", os.O_RDWR | os.O_SYNC)
    ufd = os.open(f"/dev/xdma{args.xdma_id}_user", os.O_RDWR | os.O_SYNC)
    reader = None
    try:
        with mmap.mmap(fd, 1 << 20, prot=mmap.PROT_READ | mmap.PROT_WRITE) as bar, \
             mmap.mmap(ufd, 4096, prot=mmap.PROT_READ | mmap.PROT_WRITE) as user:
            gpio = ctypes.c_uint32.from_buffer(user)
            words = (ctypes.c_uint32 * (1 << 18)).from_buffer(bar)
            try:
                loader = (out / "staged-loader.bin").read_bytes()
                bar[:len(loader)] = loader
                if bar[:len(loader)] != loader:
                    raise RuntimeError("loader BAR readback failed")
                # Publish the first command before reset release. Subsequent
                # commands use the explicit cache eviction handshake.
                first = payload[:65536]
                bar[0x10000:0x10000 + len(first)] = first
                words[0x1008 // 4] = args.address
                words[0x1010 // 4] = len(first)
                words[0x1018 // 4] = 2 if args.readback else 1
                words[0x1000 // 4] = 1
                _ = words[0x1000 // 4]
                loader_log = (out / "loader-host.log").open("w")
                env = os.environ.copy()
                env.update(U280_NO_DIFF="1", U280_LOADER_TRACE="1", DIFFTEST_XDMA_ID=str(args.xdma_id))
                reader = subprocess.Popen([str(args.host.resolve()),
                    "-i", str(out / "staged-loader.bin"), "--diff",
                    str(ROOT.parent / "xs-env/NEMU/build-shared/riscv64-nemu-interpreter-so")],
                    env=env, stdout=loader_log, stderr=subprocess.STDOUT)
                time.sleep(2)
                sequence = 0
                read_result = bytearray()
                operations = (2,) if args.readback else (1,) if args.skip_readback else (1, 2)
                for operation in operations:
                    for offset in range(0, len(payload), 65536):
                        chunk = payload[offset:offset + 65536]
                        if operation == 1:
                            bar[0x10000:0x10000 + len(chunk)] = chunk
                            if bar[0x10000:0x10000 + len(chunk)] != chunk:
                                raise RuntimeError("staging BAR readback failed")
                        sequence += 1
                        words[0x1008 // 4] = args.address + offset
                        words[0x100c // 4] = 0
                        words[0x1010 // 4] = len(chunk)
                        words[0x1014 // 4] = 0
                        words[0x1018 // 4] = operation
                        words[0x101c // 4] = 0
                        words[0x1000 // 4] = sequence
                        _ = words[0x1000 // 4]
                        deadline = time.monotonic() + 20
                        while words[0x1040 // 4] != sequence:
                            if time.monotonic() > deadline:
                                raise TimeoutError(f"mailbox op={operation} offset={offset:#x} seq={sequence} ack={words[0x1040 // 4]}")
                            time.sleep(0.001)
                        if words[0x1048 // 4]:
                            raise RuntimeError("loader rejected transfer")
                        if operation == 2:
                            result = bar[0x10000:0x10000 + len(chunk)]
                            if args.readback:
                                read_result.extend(result)
                            elif result != chunk:
                                (out / "loader-bad-readback.bin").write_bytes(result)
                                (out / "loader-expected-readback.bin").write_bytes(chunk)
                                first = next(i for i, (a, b) in enumerate(zip(result, chunk)) if a != b)
                                raise RuntimeError(f"high DDR readback mismatch at {args.address + offset + first:#x}: got {result[first]:02x}, expected {chunk[first]:02x}")
                        if offset % (1 << 20) == 0 or offset + len(chunk) == len(payload):
                            print(f"{'write' if operation == 1 else 'verify'} {offset + len(chunk)}/{len(payload)} bytes", flush=True)
                sequence += 1
                words[0x1018 // 4] = 3
                words[0x1000 // 4] = sequence
                deadline = time.monotonic() + 5
                while words[0x1040 // 4] != sequence:
                    if time.monotonic() > deadline:
                        raise TimeoutError("loader failed to park")
                    time.sleep(0.001)
                time.sleep(0.05)
                if args.readback:
                    args.readback.write_bytes(read_result[:args.length])
            finally:
                gpio.value = 1
                if reader is not None:
                    reader.terminate()
                    reader.wait(timeout=5)
                del words, gpio
    finally:
        os.close(fd)
        os.close(ufd)
        prepare_device(args.xdma_id)
    if args.readback:
        print(f"DDR read: {args.length} bytes at {args.address:#x} saved to {args.readback}", flush=True)
    elif args.skip_readback:
        print(f"DDR write complete: {len(payload)} bytes at {args.address:#x}; readback skipped", flush=True)
    elif args.zero:
        print(f"DDR zero/readback PASS: {len(payload)} bytes at {args.address:#x}", flush=True)
    else:
        print(f"DDR transfer/readback PASS: {len(payload)} bytes at {args.address:#x}", flush=True)


if __name__ == "__main__":
    main()
