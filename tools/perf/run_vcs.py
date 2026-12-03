#!/usr/bin/env python3
"""Run one bounded VCS workload and retain command, hashes, exit and raw log."""
import argparse
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import signal
import subprocess
import time


def sha256(path):
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--simv", type=Path, required=True)
    ap.add_argument("--image", type=Path, required=True)
    ap.add_argument("--reference", type=Path, required=True)
    ap.add_argument("--output", type=Path, required=True)
    ap.add_argument("--max-cycles", type=int, default=10_000_000)
    ap.add_argument("--timeout", type=float, default=1200)
    ap.add_argument("--bpu-trace", action="store_true", help="enable passive monitors in an instrumented design")
    args = ap.parse_args()
    if args.max_cycles <= 0 or args.timeout <= 0:
        ap.error("cycle and wall-time limits must be positive")
    files = {k: getattr(args, k).resolve(strict=True) for k in ("simv", "image", "reference")}
    args.output.mkdir(parents=True, exist_ok=True)
    command = [str(files["simv"]), "+workload=" + str(files["image"]),
               "+diff=" + str(files["reference"]), "+max-cycles=" + str(args.max_cycles), "+uart_tx=0"]
    if args.bpu_trace:
        command.append("+bpu-trace=" + str((args.output / "branch-trace").resolve()))
    meta = {"command": command, "cwd": str(Path.cwd()),
            "started_at": datetime.now(timezone.utc).isoformat(),
            "sha256": {k: sha256(v) for k, v in files.items()},
            "wall_timeout_seconds": args.timeout, "max_cycles": args.max_cycles,
            "diff_requested": True, "status": "running"}
    metadata = args.output / "run.json"
    # Claim this output directory before starting a simulator; never clobber a run.
    with metadata.open("x") as stream:
        json.dump(meta, stream, indent=2)
    if args.bpu_trace:
        (args.output / "branch-trace").mkdir(exist_ok=False)
    start = time.monotonic()
    # Chisel printf uses stderr, UART uses stdout. Independent buffering can
    # splice UART text into a counter line if both descriptors share one file.
    with (args.output / "sim.log").open("xb") as log, (args.output / "counters.log").open("xb") as counters:
        process = subprocess.Popen(command, stdout=log, stderr=counters,
                                   start_new_session=True)
        try:
            code = process.wait(timeout=args.timeout)
            meta["status"] = "exited"
        except (subprocess.TimeoutExpired, KeyboardInterrupt) as exc:
            meta["status"] = "timeout" if isinstance(exc, subprocess.TimeoutExpired) else "interrupted"
            os.killpg(process.pid, signal.SIGINT)
            try:
                code = process.wait(timeout=5)
            except subprocess.TimeoutExpired:
                os.killpg(process.pid, signal.SIGKILL)
                code = process.wait()
    meta.update(returncode=code, wall_seconds=time.monotonic() - start,
                finished_at=datetime.now(timezone.utc).isoformat())
    metadata.write_text(json.dumps(meta, indent=2) + "\n")
    print(json.dumps(meta, indent=2), flush=True)
    return 0 if meta["status"] == "exited" and code == 0 else 1


if __name__ == "__main__":
    raise SystemExit(main())
