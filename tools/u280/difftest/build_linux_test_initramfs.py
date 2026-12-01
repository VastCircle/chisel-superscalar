#!/usr/bin/env python3
"""Build a tiny RV64 Linux initramfs with a terminating memory smoke test."""
import argparse
import gzip
import stat
import subprocess
from pathlib import Path


SOURCE = Path(__file__).with_name("linux_test_init.c")


def add_entry(archive, name, mode, data=b"", rdevmajor=0, rdevminor=0, ino=1):
    name_bytes = name.encode() + b"\0"
    fields = (
        ino,
        mode,
        0,
        0,
        2 if stat.S_ISDIR(mode) else 1,
        0,
        len(data),
        0,
        0,
        rdevmajor,
        rdevminor,
        len(name_bytes),
        0,
    )
    archive.extend(b"070701")
    archive.extend("".join(f"{field:08x}" for field in fields).encode())
    archive.extend(name_bytes)
    archive.extend(bytes(-len(archive) % 4))
    archive.extend(data)
    archive.extend(bytes(-len(archive) % 4))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()

    output = args.output.resolve()
    output.parent.mkdir(parents=True, exist_ok=True)
    init = output.parent / "linux-test-init"
    subprocess.run([
        "riscv64-linux-gnu-gcc", "-O2", "-march=rv64ima", "-mabi=lp64",
        "-mcmodel=medany", "-msmall-data-limit=0", "-ffreestanding", "-fno-builtin",
        "-fno-stack-protector", "-fno-pie",
        "-nostdlib", "-static", "-no-pie", "-Wl,-e,_start",
        "-Wl,-Ttext=0x10000", "-Wl,--build-id=none", str(SOURCE), "-o", str(init),
    ], check=True)

    entries = [
        (".", stat.S_IFDIR | 0o755, b"", 0, 0),
        ("dev", stat.S_IFDIR | 0o755, b"", 0, 0),
        ("dev/console", stat.S_IFCHR | 0o600, b"", 5, 1),
        ("dev/null", stat.S_IFCHR | 0o666, b"", 1, 3),
        ("proc", stat.S_IFDIR | 0o555, b"", 0, 0),
        ("sys", stat.S_IFDIR | 0o555, b"", 0, 0),
        ("init", stat.S_IFREG | 0o755, init.read_bytes(), 0, 0),
    ]
    archive = bytearray()
    for ino, (name, mode, data, rdevmajor, rdevminor) in enumerate(entries, 1):
        add_entry(archive, name, mode, data, rdevmajor, rdevminor, ino)
    add_entry(archive, "TRAILER!!!", 0, ino=len(entries) + 1)
    output.write_bytes(gzip.compress(archive, compresslevel=9, mtime=0))
    print(f"Built {output} ({output.stat().st_size} bytes)")


if __name__ == "__main__":
    main()
