#!/usr/bin/env python3
"""Generate the TSMC28 UHD 1RW SRAMs used by this superscalar design.

The generated directory is deliberately self-contained.  It contains the
compiler outputs plus the MDF and TT Verilog filelist consumed by the
Chipyard-style MacroCompiler path.  The logical memories may be wider or
shallower than a physical cell; MacroCompiler performs the banking/padding
when it compiles the generated MDF.
"""

from __future__ import annotations

import argparse
import json
import os
from pathlib import Path
import re
import subprocess


MEMORY_ROOT = Path("/data2/TSMC28/Memory")
COMPILER_ROOT = MEMORY_ROOT / (
    "tsn28hpcpuhdspsram_20120200_170a/AN61001_20180125/"
    "TSMCHOME/sram/Compiler/tsn28hpcpuhdspsram_20120200_170a"
)
# Keep the physical set small. The three unusual logical geometries are built
# from heterogeneous-width or over-depth cells in dedicated wrappers.
SPECS = [
    ("superscalar_sram_1rw_64x8", 64, 8, 4, "s"),
    ("superscalar_sram_1rw_64x80", 64, 80, 4, "s"),
    ("superscalar_sram_1rw_64x112", 64, 112, 4, "s"),
    ("superscalar_sram_1rw_64x128", 64, 128, 4, "s"),
    ("superscalar_sram_1rw_256x8", 256, 8, 4, "s"),
    ("superscalar_sram_1rw_256x48", 256, 48, 4, "s"),
    ("superscalar_sram_1rw_256x80", 256, 80, 4, "s"),
    ("superscalar_sram_1rw_256x128", 256, 128, 4, "s"),
    ("superscalar_sram_1rw_1024x8", 1024, 8, 4, "s"),
    ("superscalar_sram_1rw_8x256", 8, 256, 1, "s"),
]

# TSMC's compiler models require RTSEL=2 for the mux-1, 8-word macro;
# the other generated macros use the default RTSEL=0. All use WTSEL=0.
TEST_PIN_DEFAULTS = {
    "superscalar_sram_1rw_8x256": (2, 0),
}

# This is the logical inventory emitted by GenerateSocSimTop for the current
# superscalar configuration.  The foundry compiler receives the physical
# cells in SPECS; this table documents how MacroCompiler and the three custom
# wrappers assemble those cells back into the logical memories.
LOGICAL_MEMORIES = [
    {
        "module_name": "tagArray_ext",
        "depth": 64,
        "width": 80,
        "mask_granularity": 20,
        "implementation": "direct",
        "physical_macros": ["superscalar_sram_1rw_64x80"],
    },
    {
        "module_name": "dataBanks_0_ext",
        "depth": 64,
        "width": 1024,
        "mask_granularity": 64,
        "implementation": "macrocompiler_width_split",
        "physical_macros": ["superscalar_sram_1rw_64x128"],
        "instances_per_logical": 8,
    },
    {
        "module_name": "meta_ext",
        "depth": 256,
        "width": 136,
        "mask_granularity": 34,
        "implementation": "custom_width_wrapper",
        "physical_macros": [
            "superscalar_sram_1rw_256x128",
            "superscalar_sram_1rw_256x8",
        ],
        "wrapper": "sim/tsmc28_superscalar_custom_mems.sv",
    },
    {
        "module_name": "btb_ext",
        "depth": 256,
        "width": 160,
        "mask_granularity": 40,
        "implementation": "macrocompiler_width_split",
        "physical_macros": ["superscalar_sram_1rw_256x80"],
        "instances_per_logical": 2,
    },
    {
        "module_name": "meta_0_ext",
        "depth": 256,
        "width": 128,
        "mask_granularity": 32,
        "implementation": "direct",
        "physical_macros": ["superscalar_sram_1rw_256x128"],
    },
    {
        "module_name": "btb_0_ext",
        "depth": 256,
        "width": 52,
        "mask_granularity": 13,
        "implementation": "custom_width_wrapper",
        "physical_macros": [
            "superscalar_sram_1rw_256x48",
            "superscalar_sram_1rw_256x8",
        ],
        "wrapper": "sim/tsmc28_superscalar_custom_mems.sv",
    },
    {
        "module_name": "pht_ext",
        "depth": 1024,
        "width": 8,
        "mask_granularity": 2,
        "implementation": "direct",
        "physical_macros": ["superscalar_sram_1rw_1024x8"],
    },
    {
        "module_name": "dataEvict_ext",
        "depth": 4,
        "width": 512,
        "mask_granularity": 8,
        "implementation": "custom_depth_wrapper",
        "physical_macros": ["superscalar_sram_1rw_8x256"],
        "instances_per_logical": 2,
        "wrapper": "sim/tsmc28_superscalar_custom_mems.sv",
        "address_mapping": "zero_extend_2bit_to_3bit",
    },
    {
        "module_name": "tagArray_0_ext",
        "depth": 64,
        "width": 112,
        "mask_granularity": 28,
        "implementation": "direct",
        "physical_macros": ["superscalar_sram_1rw_64x112"],
    },
    {
        "module_name": "dataArrayBanks_0_ext",
        "depth": 64,
        "width": 256,
        "mask_granularity": 64,
        "implementation": "macrocompiler_width_split",
        "physical_macros": ["superscalar_sram_1rw_64x128"],
        "instances_per_logical": 2,
    },
    {
        "module_name": "metaArraySram_ext",
        "depth": 64,
        "width": 8,
        "mask_granularity": 2,
        "implementation": "direct",
        "physical_macros": ["superscalar_sram_1rw_64x8"],
    },
    {
        "module_name": "mem_ext",
        "depth": 512,
        "width": 64,
        "mask_granularity": 8,
        "implementation": "behavioral_excluded",
        "physical_macros": [],
        "note": "SoC simulation main memory remains the existing 1R1W model",
    },
]


def validate_logical_inventory(metadata_path: Path) -> None:
    """Catch a stale SRAM library when the generated RTL changes shape."""
    if not metadata_path.is_file():
        raise RuntimeError(f"Missing logical SRAM metadata: {metadata_path}")
    inventory = json.loads(metadata_path.read_text())
    actual = {entry["module_name"]: entry for entry in inventory}
    expected_names = {entry["module_name"] for entry in LOGICAL_MEMORIES}
    unexpected = sorted(set(actual) - expected_names)
    if unexpected:
        raise RuntimeError(
            "Unmapped logical memories in current design: " + ", ".join(unexpected)
        )
    for expected in LOGICAL_MEMORIES:
        name = expected["module_name"]
        entry = actual.get(name)
        if entry is None:
            raise RuntimeError(f"Missing logical SRAM entry in {metadata_path}: {name}")
        for field in ("depth", "width", "mask_granularity"):
            if entry.get(field) != expected[field]:
                raise RuntimeError(
                    f"Stale SRAM metadata for {name}: {field}={entry.get(field)!r}, "
                    f"expected {expected[field]!r}"
                )


def logical_memory_map(metadata_path: Path) -> dict:
    inventory = json.loads(metadata_path.read_text())
    actual = {entry["module_name"]: entry for entry in inventory}
    mapped = []
    total_physical_instances = 0
    for expected in LOGICAL_MEMORIES:
        entry = actual[expected["module_name"]]
        logical_instances = len(entry.get("hierarchy", []))
        components = []
        for macro_name in expected["physical_macros"]:
            count_per_logical = expected.get("instances_per_logical", 1)
            count = logical_instances * count_per_logical
            total_physical_instances += count
            spec = next((spec for spec in SPECS if spec[0] == macro_name), None)
            if macro_name and spec is None:
                raise RuntimeError(
                    f"Mapping for {expected['module_name']} references unknown macro {macro_name}"
                )
            components.append(
                {
                    "macro": macro_name,
                    "depth": spec[1] if spec else None,
                    "width": spec[2] if spec else None,
                    "instances_per_logical": count_per_logical,
                    "total_instances": count,
                }
            )
        mapped.append(
            {
                "module_name": expected["module_name"],
                "logical_depth": expected["depth"],
                "logical_width": expected["width"],
                "mask_granularity": expected["mask_granularity"],
                "logical_instances": logical_instances,
                "implementation": expected["implementation"],
                "physical_components": components,
                "wrapper": expected.get("wrapper"),
                "address_mapping": expected.get("address_mapping"),
                "note": expected.get("note"),
            }
        )
    return {
        "technology": "TSMC28",
        "source_metadata": str(metadata_path.resolve()),
        "physical_macro_instances_total": total_physical_instances,
        "logical_memories": mapped,
    }


def write_integration_files(root: Path, metadata_path: Path, specs: list[dict]) -> None:
    work = root / "uhd"
    integration = root / "integration"
    integration.mkdir(exist_ok=True)
    mdf = [
        mdf_entry(name, depth, width, mux, *TEST_PIN_DEFAULTS.get(name, (0, 0)))
        for name, depth, width, mux, _ in SPECS
    ]
    (root / "superscalar_sram_library.mdf.json").write_text(
        json.dumps(mdf, indent=2) + "\n"
    )
    model_paths = [
        str((work / name / "VERILOG" / f"{name}_tt0p9v85c.v").resolve())
        for name, _, _, _, _ in SPECS
    ]
    (integration / "tt.v.f").write_text("\n".join(model_paths) + "\n")
    (integration / "macros.list").write_text(
        "\n".join(name for name, _, _, _, _ in SPECS) + "\n"
    )
    memory_map = logical_memory_map(metadata_path)
    (root / "memory_map.json").write_text(json.dumps(memory_map, indent=2) + "\n")
    manifest = {
        "technology": "TSMC28",
        "compiler": "tsn28hpcpuhdspsram_20120200_170a",
        "family": "1rw",
        "mask": "bit-level active-low BWEB",
        "logical_memory_source": str(metadata_path.resolve()),
        "excluded_memory": "mem_ext 512x64 (SoC simulation main memory)",
        "physical_macros": specs,
        "physical_macro_instances_total": memory_map["physical_macro_instances_total"],
        "logical_memory_map": str((root / "memory_map.json").resolve()),
        "tt_model_filelist": str((integration / "tt.v.f").resolve()),
        "mdf": str((root / "superscalar_sram_library.mdf.json").resolve()),
    }
    (root / "manifest.json").write_text(json.dumps(manifest, indent=2) + "\n")


def mdf_entry(name: str, depth: int, width: int, mux: int, rtsel: int, wtsel: int) -> dict:
    return {
        "type": "sram",
        "name": name,
        "width": width,
        "depth": str(depth),
        "family": "1rw",
        "mux": mux,
        "mask": True,
        "ports": [
            {
                "address port name": "A",
                "address port polarity": "active high",
                "clock port name": "CLK",
                "clock port polarity": "positive edge",
                "chip enable port name": "CEB",
                "chip enable port polarity": "active low",
                "write enable port name": "WEB",
                "write enable port polarity": "active low",
                "input port name": "D",
                "input port polarity": "active high",
                "output port name": "Q",
                "output port polarity": "active high",
                "mask port name": "BWEB",
                "mask port polarity": "active low",
                "mask granularity": 1,
            }
        ],
        "extra ports": [
            {"name": "RTSEL", "width": 2, "type": "constant", "value": rtsel},
            {"name": "WTSEL", "width": 2, "type": "constant", "value": wtsel},
        ],
    }


def check_output(root: Path, name: str) -> None:
    macro = root / "uhd" / name
    log = macro / "LOG" / f"{name}.log"
    required = [
        log,
        macro / "GDSII" / f"{name}.gds",
        macro / "LEF" / f"{name}.lef",
        macro / "SPICE" / f"{name}.spi",
        macro / "VERILOG" / f"{name}_tt0p9v85c.v",
        macro / "NLDM" / f"{name}_tt0p9v85c.lib",
    ]
    missing = [str(path) for path in required if not path.is_file() or path.stat().st_size == 0]
    if missing:
        raise RuntimeError("Missing compiler deliverables:\n  " + "\n  ".join(missing))
    log_text = log.read_text(errors="replace")
    if "Normal Termination." not in log_text:
        raise RuntimeError(f"Compiler did not terminate normally: {log}")
    if not re.search(r"Number of errors\s*:\s*0,\s*Number of warnings\s*:\s*0", log_text):
        raise RuntimeError(f"Compiler reported errors/warnings: {log}")
    cfg = root / "uhd" / f"{name}.cfg"
    if "BWEB_Enable = \"yes\"" not in cfg.read_text(errors="replace"):
        raise RuntimeError(f"BWEB was not enabled in {cfg}")


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--root", type=Path, required=True)
    parser.add_argument("--seq-mems-json", type=Path, required=True)
    args = parser.parse_args()
    root = args.root.resolve()
    metadata_path = args.seq_mems_json.resolve()
    validate_logical_inventory(metadata_path)
    marker = root / ".complete"
    if marker.is_file():
        for name, _, _, _, _ in SPECS:
            check_output(root, name)
        write_integration_files(
            root,
            metadata_path,
            [
                {
                    "name": name,
                    "compiler": "uhd",
                    "depth": depth,
                    "width": width,
                    "mux": mux,
                    "segment": segment,
                    "bweb": True,
                }
                for name, depth, width, mux, segment in SPECS
            ],
        )
        print(f"TSMC28 superscalar SRAM library already complete: {root}")
        return
    if (root / "uhd").exists() and any((root / "uhd").iterdir()):
        raise RuntimeError(f"Refusing to reuse a partial SRAM output directory: {root}")
    compiler_mco = COMPILER_ROOT / "tsn28hpcpuhdspsram_20120200_170a.mco"
    if not compiler_mco.is_file():
        raise RuntimeError(f"Missing TSMC28 UHD compiler data: {compiler_mco}")
    mc2_candidates = [
        MEMORY_ROOT / "1/tsmc_n28hpcpmc_20120200_110a/AN61001_20180125/TSMCHOME/sram/Compiler/tsmc_n28hpcpmc_20120200_110a/MC2_2012.02.00.d/bin",
        MEMORY_ROOT / "1/tsmc_n28hpcpmc_20120200_110a/AN61001_20180125/TSMCHOME/sram/Compiler/tsmc_n28hpcpmc_20120200_110a/MC2_2012.02.00.d/bin/Linux-64",
    ]
    mc2_bin = next((p for p in mc2_candidates if (p / "mc2-eu").is_file()), None)
    if mc2_bin is None:
        raise RuntimeError("Could not locate mc2-eu in the TSMC28 compiler tree")

    root.mkdir(parents=True, exist_ok=True)
    work = root / "uhd"
    work.mkdir()
    specs = [
        {
            "name": name,
            "compiler": "uhd",
            "depth": depth,
            "width": width,
            "mux": mux,
            "segment": segment,
            "bweb": True,
        }
        for name, depth, width, mux, segment in SPECS
    ]
    (root / "specs.json").write_text(json.dumps(specs, indent=2) + "\n")
    (work / "config.txt").write_text(
        "\n".join(f"{name} {depth} {width} {mux} {segment}" for name, depth, width, mux, segment in SPECS)
        + "\n"
    )

    env = dict(os.environ)
    env["PATH"] = str(mc2_bin) + os.pathsep + env.get("PATH", "")
    env["MC_HOME"] = str(COMPILER_ROOT)
    env.setdefault("LM_LICENSE_FILE", "/data2/tools/license/license.dat")
    command = [
        "perl",
        str(COMPILER_ROOT / "tsn28hpcpuhdspsram_170a.pl"),
        "-NonTsmcName",
        "-file",
        "config.txt",
        "-NonBIST",
        "-NonSLP",
        "-NonSD",
    ]
    (work / "command.json").write_text(json.dumps(command, indent=2) + "\n")
    with (work / "compiler.stdout.log").open("w") as stream:
        subprocess.run(command, cwd=work, env=env, stdout=stream, stderr=subprocess.STDOUT, check=True)
    for name, _, _, _, _ in SPECS:
        check_output(root, name)

    write_integration_files(root, metadata_path, specs)
    marker.write_text("compiler outputs, MDF and TT model list validated\n")
    print(f"Generated and validated {len(SPECS)} TSMC28 macros under {root}")


if __name__ == "__main__":
    main()
