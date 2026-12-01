#!/usr/bin/env python3
"""Package the current U280 image, host driver, and UART/HTIF smoke workload."""

import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import tarfile
import yaml


ROOT = Path(__file__).resolve().parents[2]
OUT = ROOT / "build/u280-current-generator"
FS_DEPLOY = ROOT / "generators/chipyard/sims/firesim/deploy"
PLATFORM = "xilinx_alveo_u280"
DESIGN = "CurrentSuperscalarFireSim"
TARGET_CONFIG = "CurrentSuperscalarFireSimConfig"
PLATFORM_CONFIG = "BaseXilinxAlveoU280Config"
QUINTUPLET = f"{PLATFORM}-firesim-{DESIGN}-{TARGET_CONFIG}-{PLATFORM_CONFIG}"
DRIVER_NAME = f"{DESIGN}-{PLATFORM}"
CARD_BDF = "0000:21:00.0"


def sha256(path):
    digest = hashlib.sha256()
    with path.open("rb") as src:
        for block in iter(lambda: src.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def safe_link(link, target):
    if link.is_symlink():
        if link.resolve() != target.resolve():
            raise SystemExit(f"Refusing to replace unrelated symlink: {link}")
        return
    if link.exists():
        raise SystemExit(f"Refusing to replace existing path: {link}")
    link.symlink_to(target, target_is_directory=target.is_dir())


def make_driver_bundle(destination):
    source_driver = OUT / "output" / DRIVER_NAME
    bundle = OUT / "deploy/package/driver"
    stamp = bundle / "source-sha256"
    source_hash = sha256(source_driver)
    if destination.is_file() and stamp.is_file() and stamp.read_text().strip() == source_hash:
        return json.loads((OUT / "deploy/driver-libraries.json").read_text())
    if bundle.exists():
        shutil.rmtree(bundle)
    (bundle / "lib").mkdir(parents=True)
    staged_driver = bundle / DRIVER_NAME
    shutil.copy2(source_driver, staged_driver)

    ldd = subprocess.check_output(["ldd", str(source_driver)], text=True)
    required = []
    for line in ldd.splitlines():
        match = re.search(r"\s+(\S+)\s+=>\s+(/\S+)\s+\(", line)
        if not match:
            continue
        soname, source = match.groups()
        if source.startswith(("/lib/", "/usr/lib/")):
            continue
        target = bundle / "lib" / soname
        shutil.copy2(Path(source).resolve(), target)
        required.append(soname)

    subprocess.run(
        ["patchelf", "--set-rpath", "$ORIGIN/lib", str(staged_driver)],
        check=True,
    )
    subprocess.run(
        ["env", "-u", "LD_LIBRARY_PATH", "ldd", str(staged_driver)],
        check=True,
        stdout=subprocess.DEVNULL,
    )
    with tarfile.open(destination, "w:gz") as archive:
        archive.add(staged_driver, arcname=DRIVER_NAME)
        archive.add(bundle / "lib", arcname="lib")
    stamp.write_text(source_hash + "\n")
    (OUT / "deploy/driver-libraries.json").write_text(json.dumps(required, indent=2) + "\n")
    return required


def main():
    subprocess.run(
        ["python3", str(ROOT / "tools/u280/prepare_sources.py"), "--check"],
        check=True,
    )
    manifest = OUT / "source-manifest.json"
    bitstream = OUT / "fpga/vivado_proj/firesim.bit"
    driver = OUT / "output" / DRIVER_NAME
    smoke = OUT / "smoke.elf"
    for path in (manifest, bitstream, driver, smoke):
        if not path.is_file():
            raise SystemExit(f"Required build artifact missing: {path}")

    device_list = subprocess.check_output(
        ["lspci", "-D", "-d", "10ee:903f"], text=True
    ).splitlines()
    discovered = [line.split()[0] for line in device_list]
    if not discovered or discovered[0] != CARD_BDF:
        raise SystemExit(
            f"Expected FireSim slot 0 to be {CARD_BDF}; current order: {discovered}"
        )

    deploy = OUT / "deploy"
    package_root = deploy / "package"
    image_dir = package_root / PLATFORM
    workload_dir = deploy / "workloads/u280-smoke"
    image_dir.mkdir(parents=True, exist_ok=True)
    workload_dir.mkdir(parents=True, exist_ok=True)
    shutil.copy2(bitstream, image_dir / "firesim.bit")
    shutil.copy2(smoke, workload_dir / "smoke.elf")

    commit = subprocess.check_output(
        ["git", "-C", str(ROOT), "rev-parse", "HEAD"], text=True
    ).strip()
    metadata = (
        f"firesim-buildquintuplet:{QUINTUPLET},"
        f"firesim-deployquintuplet:{QUINTUPLET},"
        f"firesim-buildtriplet:{DESIGN}-{TARGET_CONFIG}-{PLATFORM_CONFIG},"
        f"firesim-deploytriplet:{DESIGN}-{TARGET_CONFIG}-{PLATFORM_CONFIG},"
        f"firesim-commit:{commit}-dirty,"
        f"firesim-buildmakefrag:{ROOT / 'tools/u280/makefrag'},"
        f"firesim-deploymakefrag:{ROOT / 'tools/u280/makefrag'}"
    )
    (image_dir / "metadata").write_text(metadata + "\n")
    bitstream_tar = deploy / "firesim-current-superscalar-u280.tar.gz"
    with tarfile.open(bitstream_tar, "w:gz") as archive:
        archive.add(image_dir, arcname=PLATFORM)

    driver_tar = deploy / "driver-bundle-current-superscalar-u280.tar.gz"
    libraries = make_driver_bundle(driver_tar)

    workload_json = deploy / "workloads/u280-smoke.json"
    workload_json.write_text(json.dumps({
        "benchmark_name": "u280-smoke",
        "common_bootbinary": "smoke.elf",
        "common_rootfs": None,
        "common_outputs": [],
        "common_simulation_outputs": ["uartlog"],
    }, indent=2) + "\n")

    config_hwdb = deploy / "config_hwdb.yaml"
    config_hwdb.write_text(yaml.safe_dump({
        "u280_current_superscalar": {
            "bitstream_tar": f"file://{bitstream_tar}",
            "driver_tar": f"file://{driver_tar}",
            "deploy_quintuplet_override": QUINTUPLET,
            "deploy_makefrag_override": str(ROOT / "tools/u280/makefrag"),
            "custom_runtime_config": None,
        }
    }, sort_keys=False))

    config_runtime = deploy / "config_runtime.yaml"
    config_runtime.write_text(yaml.safe_dump({
        "run_farm": {
            "base_recipe": "run-farm-recipes/externally_provisioned.yaml",
            "recipe_arg_overrides": {
                "default_platform": "XilinxAlveoU280InstanceDeployManager",
                "default_simulation_dir": str(OUT / "runfarm"),
                "default_fpga_db": str(deploy / "fpga-db.json"),
                "run_farm_hosts_to_use": [{"localhost": "one_fpgas_spec"}],
            },
        },
        "metasimulation": {
            "metasimulation_enabled": False,
            "metasimulation_host_simulator": "verilator",
            "metasimulation_only_plusargs": "+fesvr-step-size=128 +max-cycles=100000000",
            "metasimulation_only_vcs_plusargs": "+vcs+initreg+0 +vcs+initmem+0",
        },
        "target_config": {
            "topology": "no_net_config",
            "no_net_num_nodes": 1,
            "link_latency": 6405,
            "switching_latency": 10,
            "net_bandwidth": 200,
            "profile_interval": -1,
            "default_hw_config": "u280_current_superscalar",
            "plusarg_passthrough": "+fesvr-step-size=128 +blkdev-in-mem0=128",
        },
        "tracing": {"enable": False, "output_format": 0, "selector": 1, "start": 0, "end": -1},
        "autocounter": {"read_rate": 0},
        "workload": {
            "workload_name": "u280-smoke.json",
            "terminate_on_completion": True,
            "suffix_tag": "first-u280",
        },
        "host_debug": {"zero_out_dram": False, "disable_synth_asserts": False},
        "synth_print": {"start": 0, "end": -1, "cycle_prefix": True},
    }, sort_keys=False))

    fpga_db = deploy / "fpga-db.json"
    db = json.loads(Path("/opt/firesim-db.json").read_text())
    selected = next(entry for entry in db if entry["bdf"] == CARD_BDF.removeprefix("0000:"))
    fpga_db.write_text(json.dumps([selected], indent=2) + "\n")

    manager_workloads = FS_DEPLOY / "workloads"
    safe_link(manager_workloads / "u280-smoke.json", workload_json)
    safe_link(manager_workloads / "u280-smoke", workload_dir)

    runtime_data = yaml.safe_load(config_runtime.read_text())
    hwdb_data = yaml.safe_load(config_hwdb.read_text())
    assert runtime_data["target_config"]["default_hw_config"] == "u280_current_superscalar"
    assert runtime_data["run_farm"]["recipe_arg_overrides"]["run_farm_hosts_to_use"] == [
        {"localhost": "one_fpgas_spec"}
    ]
    assert hwdb_data["u280_current_superscalar"]["deploy_quintuplet_override"] == QUINTUPLET
    assert sha256(manager_workloads / "u280-smoke" / "smoke.elf") == sha256(smoke)
    with tarfile.open(bitstream_tar, "r:gz") as archive:
        members = archive.getnames()
        packed_metadata = archive.extractfile(f"{PLATFORM}/metadata").read().decode().strip()
        assert f"{PLATFORM}/firesim.bit" in members and packed_metadata == metadata
    with tarfile.open(driver_tar, "r:gz") as archive:
        assert DRIVER_NAME in archive.getnames()
    artifacts = {
        "quintuplet": QUINTUPLET,
        "selected_slot0_bdf": CARD_BDF,
        "selected_card_uid": selected["uid"],
        "bitstream_tar": str(bitstream_tar),
        "driver_tar": str(driver_tar),
        "driver_shared_libraries": libraries,
        "workload": str(workload_json),
        "runtime_config": str(config_runtime),
        "hwdb_config": str(config_hwdb),
        "fpga_db": str(fpga_db),
        "hardware_programmed": False,
    }
    (deploy / "manifest.json").write_text(json.dumps(artifacts, indent=2) + "\n")
    print(json.dumps(artifacts, indent=2))


if __name__ == "__main__":
    main()
