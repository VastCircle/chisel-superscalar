#!/usr/bin/env python3
"""Run baseline performance firmware without draining the DiffTest stream.

The target must have U280PerfMailbox ABI v1. The C2H fd is claimed exclusively
but is NOT read between reset release and completion. Results come from GPIO2.
"""
import argparse
import ctypes
import hashlib
import json
import mmap
import os
from pathlib import Path
import re
import struct
import time

from run_isa import prepare_device, resolve_device

MAGIC = 0x55325031
RAM_BASE = 0x80000000
RAM_BYTES = 1 << 20


def load_elf(path):
    """Extract checked RV64 little-endian PT_LOAD bytes into the BAR window."""
    data = Path(path).read_bytes()
    if len(data) < 64 or data[:6] != b'\x7fELF\x02\x01':
        raise ValueError('Expected a little-endian ELF64 workload')
    header = struct.unpack_from('<16sHHIQQQIHHHHHH', data)
    if header[2] != 243 or header[4] != RAM_BASE:
        raise ValueError('Expected RISC-V ELF entry 0x80000000')
    phoff, phentsize, phnum = header[5], header[9], header[10]
    if phentsize < 56 or phoff + phentsize * phnum > len(data):
        raise ValueError('Malformed ELF program-header table')
    image = bytearray(RAM_BYTES)
    segments = []
    for n in range(phnum):
        typ, flags, off, vaddr, paddr, filesz, memsz, align = struct.unpack_from('<IIQQQQQQ', data, phoff+n*phentsize)
        if typ != 1 or memsz == 0:
            continue
        if filesz > memsz or off + filesz > len(data):
            raise ValueError('Malformed ELF load segment')
        if paddr < RAM_BASE or paddr + memsz > RAM_BASE + RAM_BYTES:
            raise ValueError('Workload exceeds the mapped low 1 MiB DDR window')
        start = paddr - RAM_BASE
        image[start:start+filesz] = data[off:off+filesz]
        segments.append({'address': paddr, 'file_bytes': filesz, 'memory_bytes': memsz})
    if not segments:
        raise ValueError('ELF contains no loadable memory')
    return image, segments


def parse_coremark(text, clock_hz, expected_iterations, allow_short=False):
    def number(pattern):
        matches = re.findall(pattern, text, re.MULTILINE)
        if len(matches) != 1:
            raise ValueError(f'Expected one result for {pattern!r}; got {len(matches)}')
        return int(matches[0])
    cycles = number(r'^Total ticks\s*:\s*(\d+)\s*$')
    iterations = number(r'^Iterations\s*:\s*(\d+)\s*$')
    instructions = number(r'^U280 timed instructions:\s*(\d+)\s*$')
    exit_code = number(r'^U280_PERF_EXIT code=(\d+)\s*$')
    crcs = {}
    for name in ['seedcrc', 'crclist', 'crcmatrix', 'crcstate', 'crcfinal']:
        found = re.findall(r'(?:^|\])'+name+r'\s*:\s*0x([0-9a-fA-F]+)\s*$', text, re.MULTILINE)
        if len(found) != 1:
            raise ValueError(f'Expected one {name} CRC')
        crcs[name] = int(found[0], 16)
    expected = {'seedcrc': 0xe9f5, 'crclist': 0xe714, 'crcmatrix': 0x1fd7, 'crcstate': 0x8e3a}
    crc_ok = all(crcs[k] == v for k, v in expected.items())
    short = 'at least 10 secs' in text
    valid_message = 'Correct operation validated' in text
    errors = [line for line in text.splitlines() if 'ERROR!' in line and 'at least 10 secs' not in line]
    passed = (cycles > 0 and instructions > 0 and iterations == expected_iterations
              and exit_code == 0 and crc_ok and not errors
              and ((valid_message and not short) or (allow_short and short)))
    return {'functional_pass': passed, 'iterations': iterations, 'timed_cycles': cycles,
            'timed_instructions': instructions, 'exit_code': exit_code,
            'crc_all_match': crc_ok, 'crc_values': {k: hex(v) for k, v in crcs.items()},
            'minimum_10_second_warning': short, 'coremark_validation_message': valid_message,
            'coremark_per_MHz': iterations*1e6/cycles if cycles else None,
            'coremark_at_configured_clock': iterations*clock_hz/cycles if cycles else None,
            'timed_seconds_at_configured_clock': cycles/clock_hz,
            'unexpected_errors': errors, 'official_score_claimed': False}


def check_clock_continuity(core_cycles, ref_cycles):
    # Completion crosses two reference-clock synchronizer stages. Any long
    # pause caused by diagnostic backpressure must fail, rather than be hidden
    # by dividing an active cycle count by the nominal oscillator frequency.
    return core_cycles > 0 and 0 <= ref_cycles-core_cycles <= 8


class Mailbox:
    def __init__(self, device):
        self.fd = os.open(f'/dev/xdma{device}_user', os.O_RDWR | os.O_SYNC)
        self.mem = mmap.mmap(self.fd, 4096, flags=mmap.MAP_SHARED, prot=mmap.PROT_READ | mmap.PROT_WRITE)
        self.words = (ctypes.c_uint32 * 1024).from_buffer(self.mem)
        self.control = int(self.words[0]) & 0xffff

    def write_control(self, value):
        self.words[0] = value
        if int(self.words[0]) != value:
            raise RuntimeError('GPIO control write/readback mismatch')

    def read(self, index):
        if not 0 <= index < 65536:
            raise ValueError('Mailbox index out of range')
        self.write_control((index << 16) | self.control)
        _ = int(self.words[2])
        return int(self.words[2])

    def counter(self, low_index):
        # Completion counters are frozen. This also handles a live reference
        # counter read safely across a low-word rollover.
        for _ in range(8):
            hi = self.read(low_index+1)
            lo = self.read(low_index)
            if self.read(low_index+1) == hi:
                return (hi << 32) | lo
        raise RuntimeError('Could not read coherent mailbox counter')

    def close(self):
        del self.words
        self.mem.close()
        os.close(self.fd)


def stage_image(device, image):
    fd = os.open(f'/dev/xdma{device}_bypass', os.O_RDWR | os.O_SYNC)
    try:
        with mmap.mmap(fd, RAM_BYTES, flags=mmap.MAP_SHARED,
                       prot=mmap.PROT_READ | mmap.PROT_WRITE) as mem:
            mem[:] = image
            words = (ctypes.c_uint32 * (RAM_BYTES//4)).from_buffer(mem)
            try:
                for n, (expected,) in enumerate(struct.iter_unpack('<I', image)):
                    if words[n] != expected:
                        raise RuntimeError(f'DDR stage/readback mismatch at 0x{n*4:x}')
            finally:
                del words
    finally:
        os.close(fd)


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument('elf', type=Path)
    ap.add_argument('--iterations', type=int, default=1000)
    ap.add_argument('--xdma-id', type=int)
    ap.add_argument('--output', type=Path, required=True)
    ap.add_argument('--timeout', type=float, default=120)
    ap.add_argument('--allow-short', action='store_true', help='Functional smoke only; accept the duration warning')
    args = ap.parse_args()
    image, segments = load_elf(args.elf)
    device = resolve_device(args.xdma_id)
    if args.output.exists():
        raise RuntimeError('Use a new output directory to preserve previous evidence')
    args.output.mkdir(parents=True)
    result = {'status': 'IN_PROGRESS', 'target_bdf': '0000:21:00.0', 'xdma_id': device,
              'elf': str(args.elf.resolve()), 'elf_sha256': hashlib.sha256(args.elf.read_bytes()).hexdigest(),
              'c2h_bytes_read_during_run': 0, 'nemu_comparison': False, 'segments': segments}
    result_path = args.output/'result.json'
    result_path.write_text(json.dumps(result, indent=2)+'\n')
    claim = None
    mailbox = None
    prepared = False
    try:
        # Reject an old image before resetting it, and claim C2H before any
        # control write so an existing reader fails closed with EBUSY.
        claim = os.open(f'/dev/xdma{device}_c2h_0', os.O_RDONLY)
        mailbox = Mailbox(device)
        if mailbox.read(0) != MAGIC:
            raise RuntimeError('U280 performance mailbox ABI v1 is absent; program the performance-capable image first')
        clock_hz = mailbox.read(10)
        if clock_hz != 50000000:
            raise RuntimeError(f'Expected the 50 MHz performance image; mailbox says {clock_hz}')
        mailbox.close(); mailbox = None
        os.close(claim); claim = None
        result['drained_before'] = prepare_device(device)
        prepared = True
        claim = os.open(f'/dev/xdma{device}_c2h_0', os.O_RDONLY)
        mailbox = Mailbox(device)
        mailbox.control = 7  # CPU/stream reset asserted, performance requested.
        mailbox.write_control(7)
        deadline = time.monotonic()+2
        while mailbox.read(1) & 9 != 9:
            if time.monotonic() >= deadline:
                raise RuntimeError('Performance mode was not acknowledged while CPU reset was held')
            time.sleep(0.001)
        stage_image(device, image)
        result.update(clock_hz=clock_hz, loaded_and_verified_bytes=len(image))
        result_path.write_text(json.dumps(result, indent=2)+'\n')
        start = time.monotonic()
        mailbox.control = 4  # Release reset; keep mode request and C2H unconsumed.
        mailbox.write_control(4)
        while True:
            status = mailbox.read(1)
            if not status & 1:
                raise RuntimeError('Effective performance mode dropped during execution')
            if status & 2:
                break
            if time.monotonic()-start >= args.timeout:
                raise TimeoutError('No EOT completion before the bounded performance-run timeout')
            time.sleep(0.05)
        elapsed = time.monotonic()-start
        length, capacity = mailbox.read(2), mailbox.read(3)
        if status & 4 or length > capacity:
            raise RuntimeError('Independent result log overflowed; no valid score can be claimed')
        core_cycles, ref_cycles = mailbox.counter(4), mailbox.counter(6)
        console = bytearray()
        for n in range((length+3)//4):
            console.extend(struct.pack('<I', mailbox.read(0x100+n)))
        console = bytes(console[:length])
        (args.output/'console.bin').write_bytes(console)
        text = console.decode('ascii', errors='strict').replace('\r\n', '\n')
        (args.output/'console.log').write_text(text)
        parsed = parse_coremark(text, clock_hz, args.iterations, args.allow_short)
        continuity = check_clock_continuity(core_cycles, ref_cycles)
        result.update(parsed, core_cycles_until_eot=core_cycles, ref_cycles_until_eot=ref_cycles,
                      reference_minus_cpu_cycles=ref_cycles-core_cycles,
                      continuous_clock_verified=continuity, host_completion_seconds=elapsed,
                      console_bytes=length, console_capacity=capacity,
                      status='PASS' if parsed['functional_pass'] and continuity else 'FAIL')
    except Exception as exc:
        result.update(status='ERROR', error=repr(exc))
        raise
    finally:
        if mailbox is not None:
            mailbox.close()
        if claim is not None:
            os.close(claim)
        if prepared:
            try:
                result['drained_after'] = prepare_device(device)
                result['left_in_reset'] = True
            except Exception as cleanup:
                result.update(status='ERROR', cleanup_error=repr(cleanup), left_in_reset=False)
        result_path.write_text(json.dumps(result, indent=2)+'\n')
    print(json.dumps(result, indent=2))
    return 0 if result['status'] == 'PASS' else 1


if __name__ == '__main__':
    raise SystemExit(main())
