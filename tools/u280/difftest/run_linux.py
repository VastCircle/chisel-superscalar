#!/usr/bin/env python3
"""Boot native U280 Linux with a terminating userspace memory smoke test."""
import argparse
from datetime import datetime
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import time

from run_isa import prepare_device, clear_ddr_window, resolve_device

ROOT = Path(__file__).resolve().parents[3]
TOOLS = ROOT / "tools/u280/difftest"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, default=ROOT / "build/u280-difftest/linux-20261126")
    parser.add_argument("--xdma-id", type=int, help="default: detect target PCIe BDF")
    parser.add_argument("--kernel", type=Path,
                        default=ROOT / "workload/linux-6.6.0-superscalar/arch/riscv/boot/Image")
    parser.add_argument("--initramfs", type=Path,
                        help="use a custom initramfs instead of the built-in exit test")
    parser.add_argument("--vmlinux", type=Path, default=ROOT / "workload/linux-6.6.0-superscalar/vmlinux")
    parser.add_argument("--host", type=Path, default=ROOT / "build/u280-difftest/build/fpga-host-linux-watch")
    parser.add_argument("--skip-host-build", action="store_true",
                        help="reuse --host instead of rebuilding the shared Linux host binary")
    parser.add_argument("--skip-ddr-readback", action="store_true",
                        help="skip immediate CPU DDR readback checks while staging kernel/initramfs")
    parser.add_argument("--preloaded-high-ddr", action="store_true",
                        help="reuse previously staged kernel/initramfs in high DDR")
    parser.add_argument("--no-difftest", action="store_true",
                        help="run Linux with NEMU comparison disabled")
    parser.add_argument("--scrub-ddr-bytes", type=lambda value: int(value, 0), default=64 << 20,
                        help="zero and verify this many bytes from 0x80100000 before staging (default: 64 MiB)")
    parser.add_argument("--timeout", type=int, default=300)
    parser.add_argument("--max-instrs", type=int, default=1000000000)
    parser.add_argument("--store-ila-server", metavar="HOST:PORT",
                        help="arm the routed store-path ILA before starting Linux")
    parser.add_argument("--store-ila-build", type=Path,
                        help="isolated Vivado build root containing vivado/*_wrapper.ltx")
    parser.add_argument("--store-ila-trigger-pc", default="80000088",
                        help="hex ROB-head PC to match after a sustained no-commit interval")
    args = parser.parse_args()
    if bool(args.store_ila_server) != bool(args.store_ila_build):
        parser.error("--store-ila-server and --store-ila-build must be specified together")
    if args.scrub_ddr_bytes < 0 or args.scrub_ddr_bytes > 0x0ff00000:
        parser.error("--scrub-ddr-bytes must fit the reserved DDR window")
    if args.preloaded_high_ddr and args.scrub_ddr_bytes:
        parser.error("preloaded high DDR cannot be scrubbed; pass --scrub-ddr-bytes 0")
    if args.preloaded_high_ddr and args.initramfs is None:
        parser.error("the built-in terminating initramfs requires fresh high-DDR staging")
    args.xdma_id = resolve_device(args.xdma_id)
    out = args.output.resolve()
    out.mkdir(parents=True, exist_ok=True)
    run = out / ("boot-" + datetime.now().strftime("%Y%m%d-%H%M%S"))
    run.mkdir()
    if args.initramfs is None:
        args.initramfs = out / "linux-test-initramfs.cpio.gz"
        subprocess.run([sys.executable, str(TOOLS / "build_linux_test_initramfs.py"),
                        "--output", str(args.initramfs)], check=True)
    if args.skip_host_build:
        if not args.host.is_file() or not os.access(args.host, os.X_OK):
            raise FileNotFoundError(f"reusable Linux host is not executable: {args.host}")
        loader_env = os.environ.copy()
        loader_env["TMPDIR"] = str(out / "compiler-tmp")
        subprocess.run([
            "riscv64-unknown-elf-gcc", "-O2", "-march=rv64ima", "-mabi=lp64", "-mcmodel=medany",
            "-nostdlib", "-nostartfiles", "-fno-builtin",
            "-Wl,-Ttext=0x80000000,-e,_start",
            str(TOOLS / "staged_loader.c"), "-o", str(out / "staged-loader.elf")
        ], env=loader_env, check=True)
    else:
        subprocess.run(["bash", str(TOOLS / "build_linux_host.sh"), str(out)], check=True)
    ramfs = args.initramfs.read_bytes()
    dts = (TOOLS / "u280-linux.dts").read_text().replace(
        "linux,initrd-end = <0 0x820001a8>;",
        f"linux,initrd-end = <0 0x{0x82000000 + len(ramfs):x}>;")
    (out / "u280.dts").write_text(dts)
    subprocess.run(["dtc", "-I", "dts", "-O", "dtb", "-o", str(out / "u280.dtb"), str(out / "u280.dts")], check=True)
    build_env = os.environ.copy()
    build_env["TMPDIR"] = str(out / "compiler-tmp")
    subprocess.run(["make", "-C", str(ROOT / "workload/opensbi"), "-j8",
                    f"O={out / 'opensbi'}", "PLATFORM=generic", "CROSS_COMPILE=riscv64-linux-gnu-",
                    "PLATFORM_RISCV_XLEN=64", "PLATFORM_RISCV_ISA=rv64ima", "PLATFORM_RISCV_ABI=lp64",
                    "FW_TEXT_START=0x80000000", f"FW_FDT_PATH={out / 'u280.dtb'}",
                    "FW_JUMP_ADDR=0x80200000", "FW_JUMP_FDT_ADDR=0x82200000", "FW_PAYLOAD=n"], env=build_env, check=True)
    nm = subprocess.check_output(["riscv64-linux-gnu-nm", "-n", str(args.vmlinux)], text=True)
    console_target = next(line.split()[0] for line in nm.splitlines()
                          if line.endswith(" sifive_serial_console_putchar"))
    image = bytearray(0x2200000 + (out / "u280.dtb").stat().st_size)
    firmware = (out / "opensbi/platform/generic/firmware/fw_jump.bin").read_bytes()
    kernel = args.kernel.read_bytes()
    if len(kernel) > 0x1e00000 or len(ramfs) > 0x200000:
        raise ValueError("image does not fit the selected kernel/initramfs/DTB layout")
    image[:len(firmware)] = firmware
    image[0x200000:0x200000 + len(kernel)] = kernel
    image[0x2000000:0x2000000 + len(ramfs)] = ramfs
    image[0x2200000:] = (out / "u280.dtb").read_bytes()
    (out / "linux-boot.bin").write_bytes(image)
    record = {"kernel": str(args.kernel.resolve()), "kernel_sha256": hashlib.sha256(kernel).hexdigest(),
              "initramfs": str(args.initramfs.resolve()),
              "ramfs_sha256": hashlib.sha256(ramfs).hexdigest(), "xdma_id": args.xdma_id,
              "host": str(args.host.resolve()), "host_sha256": hashlib.sha256(args.host.read_bytes()).hexdigest(),
              "host_rebuilt": not args.skip_host_build,
              "high_ddr_preloaded": args.preloaded_high_ddr,
              "ddr_scrub_bytes": 0 if args.preloaded_high_ddr else args.scrub_ddr_bytes,
              "ddr_write_readback": "SKIPPED" if args.skip_ddr_readback else "CHECKED",
              "nemu_comparison": not args.no_difftest, "result": "IN_PROGRESS"}
    result_path = run / "result.json"
    result_path.write_text(json.dumps(record, indent=2) + "\n")
    capture_process = None
    capture_log = None
    try:
        if not args.preloaded_high_ddr:
            if args.scrub_ddr_bytes:
                scrub_command = [sys.executable, str(TOOLS / "stage_ddr.py"),
                                 "--zero", "--address", "0x80100000",
                                 "--length", str(args.scrub_ddr_bytes),
                                 "--output", str(out), "--host", str(args.host.resolve()),
                                 "--xdma-id", str(args.xdma_id)]
                if args.skip_ddr_readback:
                    scrub_command.append("--skip-readback")
                subprocess.run(scrub_command, check=True)
            for path, address in ((args.kernel, "0x80200000"),
                                  (args.initramfs, "0x82000000"),
                                  (out / "u280.dtb", "0x82200000")):
                stage_command = [sys.executable, str(TOOLS / "stage_ddr.py"), str(path.resolve()),
                                 "--address", address, "--output", str(out), "--host", str(args.host.resolve()),
                                 "--xdma-id", str(args.xdma_id)]
                if args.skip_ddr_readback:
                    stage_command.append("--skip-readback")
                subprocess.run(stage_command, check=True)
        else:
            record["ddr_stage"] = "REUSED_PRELOADED_HIGH_DDR"
            result_path.write_text(json.dumps(record, indent=2) + "\n")
        prepare_device(args.xdma_id)
        if args.scrub_ddr_bytes:
            clear_ddr_window(args.xdma_id)
        console = run / "console.log"
        env = os.environ.copy()
        if args.no_difftest:
            env["U280_NO_DIFF"] = "1"
        else:
            env.pop("U280_NO_DIFF", None)
        env.update(U280_PRELOADED_HIGH_DDR="1", U280_CONSOLE=str(console),
                   U280_CONSOLE_TARGET="0x" + console_target, DIFFTEST_XDMA_ID=str(args.xdma_id))
        command = [str(args.host.resolve()), "--diff",
                   str(ROOT.parent / "xs-env/NEMU/build-shared/riscv64-nemu-interpreter-so"),
                   "-i", str(out / "linux-boot.bin"), "--max-instrs", str(args.max_instrs)]
        record["command"] = command
        if args.store_ila_server:
            capture_script = ROOT / "build/u280-difftest-store-path-ila-20261128/ila/capture_store_ila.tcl"
            if not capture_script.is_file():
                raise FileNotFoundError(f"store ILA capture script not found: {capture_script}")
            capture_env = os.environ.copy()
            capture_env["U280_DIFFTEST_BUILD_DIR"] = str(args.store_ila_build.resolve())
            capture_log = (run / "store-ila.log").open("w")
            capture_command = ["/tools/Xilinx/Vivado/2021.1/bin/vivado", "-mode", "batch",
                               "-source", str(capture_script), "-tclargs", "basicwait",
                               args.store_ila_server, args.store_ila_trigger_pc]
            record["store_ila_command"] = capture_command
            capture_process = subprocess.Popen(capture_command, env=capture_env,
                                               stdout=capture_log, stderr=subprocess.STDOUT)
            arm_deadline = time.monotonic() + 180
            while time.monotonic() < arm_deadline:
                capture_output = (run / "store-ila.log").read_text(errors="replace")
                if "U280_STORE_ILA_ARMED_WAITING" in capture_output:
                    record["store_ila"] = "ARMED"
                    result_path.write_text(json.dumps(record, indent=2) + "\n")
                    break
                if capture_process.poll() is not None:
                    raise RuntimeError(f"store ILA setup exited {capture_process.returncode}: {capture_output[-2000:]}")
                time.sleep(1)
            else:
                raise TimeoutError("store ILA did not arm within 180 seconds")
        started = time.monotonic()
        with (run / "host.log").open("w") as log:
            process = subprocess.Popen(command, env=env, stdout=log, stderr=subprocess.STDOUT)
            try:
                while process.poll() is None:
                    text = console.read_text(errors="replace") if console.exists() else ""
                    if "[rv64-init] RV64IMA memory smoke PASS" in text:
                        record["result"] = "LINUX_TEST_PASS"
                        break
                    if "[rv64-init] RV64IMA memory smoke FAIL" in text:
                        record["result"] = "LINUX_TEST_FAIL"
                        break
                    if "Attempted to kill init! exitcode=0x00000000" in text:
                        record["result"] = "LINUX_TEST_PASS"
                        break
                    if "Attempted to kill init! exitcode=0x00000001" in text:
                        record["result"] = "LINUX_TEST_FAIL"
                        break
                    if "[rv64-init] RV64IMA Linux userspace reached /init" in text:
                        record["result"] = "LINUX_USERSPACE_REACHED"
                        break
                    if "Kernel panic" in text or "Oops:" in text:
                        record["result"] = "GUEST_FAILURE"
                        break
                    if time.monotonic() - started >= args.timeout:
                        record["result"] = "TIMEOUT"
                        break
                    time.sleep(1)
            finally:
                if process.poll() is None:
                    process.send_signal(2)
                    try:
                        process.wait(timeout=5)
                    except subprocess.TimeoutExpired:
                        process.kill()
                        process.wait()
        if record["result"] == "IN_PROGRESS":
            host_output = (run / "host.log").read_text(errors="replace")
            if "different at pc =" in host_output or "FAILED at pc =" in host_output:
                record["result"] = "DIFFTEST_MISMATCH"
            else:
                record["result"] = "EXITED_WITHOUT_USERSPACE_MARKER"
        record["host_returncode"] = process.returncode
        record["elapsed_seconds"] = time.monotonic() - started
        if capture_process is not None:
            try:
                capture_process.wait(timeout=10)
            except subprocess.TimeoutExpired:
                record["store_ila"] = "ARMED_NO_TRIGGER_BEFORE_HOST_EXIT"
    except Exception as exc:
        record["result"] = "ERROR"
        record["error"] = str(exc)
        raise
    finally:
        if capture_process is not None and capture_process.poll() is None:
            capture_process.terminate()
            try:
                capture_process.wait(timeout=10)
            except subprocess.TimeoutExpired:
                capture_process.kill()
                capture_process.wait(timeout=5)
        if capture_log is not None:
            capture_log.close()
        if capture_process is not None:
            capture_text = (run / "store-ila.log").read_text(errors="replace")
            match = next((line.split("=", 1)[1] for line in capture_text.splitlines()
                          if line.startswith("U280_STORE_ILA_WAVEFORM=")), None)
            if match:
                record["store_ila"] = "CAPTURED"
                record["store_ila_waveform"] = match
            elif record.get("store_ila") == "ARMED":
                record["store_ila"] = "ARMED_NO_TRIGGER"
        prepare_device(args.xdma_id)
        result_path.write_text(json.dumps(record, indent=2) + "\n")
    print(json.dumps(record, indent=2))
    return 0 if record["result"] in ("LINUX_TEST_PASS", "LINUX_USERSPACE_REACHED") else 1


if __name__ == "__main__":
    raise SystemExit(main())
