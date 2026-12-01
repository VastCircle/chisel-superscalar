#!/usr/bin/env python3
"""Run reproducible LSU regressions without accessing an FPGA."""

import argparse
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import re
import signal
import subprocess
import sys


ROOT = Path(__file__).resolve().parents[2]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--seeds", default="0x5a17,0x10203040,0x6d656d,0xdeadbeef")
    parser.add_argument("--cycles", type=int, default=1200,
                        help="random SQ lifecycle cycles per seed")
    parser.add_argument("--episodes", type=int, default=24,
                        help="shared MEM integration episodes per timing seed")
    parser.add_argument("--timing-seed", type=lambda s: int(s, 0),
                        help="override the independent integration timing RNG")
    parser.add_argument("--waves", action="store_true", help="save VCD for the new suites")
    parser.add_argument("--output", type=Path,
                        default=Path("build/lsu-regression") / datetime.now().strftime("%Y%m%d-%H%M%S"))
    parser.add_argument("--new-only", action="store_true",
                        help="run only the new integration and SQ lifecycle suites")
    parser.add_argument("--system", action="store_true",
                        help="run production LSU/SBuffer/DCache/MMU/PTW/MMIO integration and PMA/PMP suites")
    parser.add_argument("--storage", choices=("reg", "sram", "both"), default="both",
                        help="array implementations for --system")
    parser.add_argument("--test-filter", help="run --system cases whose name contains this text")
    args = parser.parse_args()
    if args.system and args.new_only:
        parser.error("--system and --new-only select different campaigns")
    if args.test_filter and not args.system:
        parser.error("--test-filter requires --system")
    seeds = [int(value.strip(), 0) for value in args.seeds.split(",")]
    if not seeds or any(seed < 0 or seed > (1 << 63) - 1 for seed in seeds):
        parser.error("seeds must be nonnegative signed 64-bit integers")
    if args.cycles < 1 or args.episodes < 1:
        parser.error("cycles and episodes must be positive")
    output = args.output.resolve()
    if not output.is_relative_to(ROOT / "build"):
        parser.error("output must be under the repository build/ directory")
    output.mkdir(parents=True, exist_ok=True)
    if (output / "manifest.json").exists():
        parser.error("output already contains a run; choose a new output directory")
    temporary = output / "compiler-tmp"
    temporary.mkdir()
    env = os.environ.copy()
    env.update(LSU_TEST_SEEDS=",".join(map(str, seeds)),
               LSU_TEST_CYCLES=str(args.cycles), LSU_TEST_EPISODES=str(args.episodes),
               LSU_TEST_OUT=str(output.relative_to(ROOT)), TMPDIR=str(temporary),
               LSU_TEST_WAVE="1" if args.waves else "0")
    env["LSU_SYSTEM_STORAGE"] = "reg,sram" if args.storage == "both" else args.storage
    if args.timing_seed is not None:
        env["LSU_TIMING_SEED"] = str(args.timing_seed)
    else:
        env.pop("LSU_TIMING_SEED", None)
    source_files = [ROOT / "build.sc"]
    for path in ("src/main/scala/superscalar/lsu", "src/test/scala/superscalar/lsu",
                 "src/main/scala/superscalar/common", "src/main/scala/superscalar/backend",
                 "src/main/scala/superscalar/mmu", "src/test/scala/superscalar/mmu"):
        source_files.extend(sorted((ROOT / path).rglob("*.scala")))
    manifest = {
        "started": datetime.now(timezone.utc).isoformat(),
        "git_head": subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=ROOT, text=True).strip(),
        "seeds": seeds, "cycles_per_seed": args.cycles, "episodes_per_seed": args.episodes,
        "timing_seed_override": args.timing_seed, "waves": args.waves,
        "scope": ("production LSU/SBuffer/DCache/Uncache/MMU/TLB/PTW; external TileLink RAM/device model"
                  if args.system else "identity TLB, fixed-word hit cache, real MEM slice/StoreUnit/LoadUnit/SQ/LQ; separate DCache regressions"),
        "storage": args.storage if args.system else None,
        "source_sha256": {str(p.relative_to(ROOT)): hashlib.sha256(p.read_bytes()).hexdigest()
                          for p in source_files},
        "results": [],
    }
    path = output / "manifest.json"

    def save():
        path.write_text(json.dumps(manifest, indent=2) + "\n")

    commands = [["mill", "-i", "superscalar.lsuBoundaryTest.test"]]
    if args.system:
        commands = [["mill", "-i", "superscalar.lsuSystemTest.test"],
                    ["mill", "-i", "superscalar.mmuBoundaryTest.test"]]
        if args.test_filter:
            commands = [["mill", "-i", "superscalar.lsuSystemTest.testOnly",
                         "superscalar.lsu.LSUSystemIntegrationTest", "--", "-z", args.test_filter]]
    elif args.new_only:
        commands = [["mill", "-i", "superscalar.lsuBoundaryTest.testOnly",
                     "superscalar.lsu.LSUBoundaryIntegrationTest",
                     "superscalar.lsu.StoreQueueLifecycleTest"]]
    else:
        commands.extend([["mill", "-i", "superscalar.dcacheTest.test"],
                         ["mill", "-i", "superscalar.memReadTest.test"]])
    save()
    overall = 0
    for index, command in enumerate(commands):
        log_path = output / f"{index + 1}-{command[2]}.log"
        record = {"command": command, "log": str(log_path), "state": "running"}
        manifest["results"].append(record)
        save()
        print("Running:", " ".join(command), flush=True)
        with log_path.open("w") as log:
            child = subprocess.Popen(command, cwd=ROOT, env=env, stdout=log,
                                     stderr=subprocess.STDOUT, start_new_session=True)
            try:
                code = child.wait()
            except KeyboardInterrupt:
                os.killpg(child.pid, signal.SIGTERM)
                child.wait()
                code = 130
        text = re.sub(r"\x1b\[[0-9;]*m", "", log_path.read_text(errors="replace"))
        record.update(returncode=code, state="pass" if code == 0 else "fail",
                      summary=[line for line in text.splitlines()
                               if re.search(r"Total number of tests|Tests: succeeded|\*\*\* FAILED|targets failed", line)])
        save()
        print("\n".join(record["summary"]), flush=True)
        print(f"exit={code}; log={log_path}", flush=True)
        if code:
            overall = code
            break
    manifest["finished"] = datetime.now(timezone.utc).isoformat()
    manifest["returncode"] = overall
    manifest["source_changed_during_run"] = [name for name, expected in manifest["source_sha256"].items()
        if not (ROOT / name).exists() or hashlib.sha256((ROOT / name).read_bytes()).hexdigest() != expected]
    save()
    print("Manifest:", path, flush=True)
    return overall


if __name__ == "__main__":
    sys.exit(main())
