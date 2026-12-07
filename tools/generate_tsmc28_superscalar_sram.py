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
# Keep the physical set small. Dedicated wrappers assemble logical memories
# with profile-dependent widths or depths that the compiler cannot tile.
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

# These are the logical memories that are stable across core profiles.  Width
# and mask geometry for the predictor and I-cache data are read from the
# generated inventory below; those fields legitimately differ between the
# baseline and mega profiles.
LOGICAL_MEMORY_NAMES = (
    "tag_array_ext",
    "data_banks_0_ext",
    "meta_0_ext",
    "btb_0_ext",
    "pht_ext",
    "data_evict_ext",
    "tag_array_0_ext",
    "data_array_banks_0_ext",
    "meta_array_sram_ext",
    "mem_ext",
)

FIXED_LOGICAL_MEMORIES = [
    {
        "module_name": "tag_array_ext",
        "depth": 64,
        "width": 80,
        "mask_granularity": 20,
        "implementation": "direct",
        "physical_macros": ["superscalar_sram_1rw_64x80"],
    },
    {
        "module_name": "data_banks_0_ext",
        "depth": 64,
        "width": 1024,
        "mask_granularity": None,
        "implementation": "macrocompiler_width_split",
        "physical_macros": ["superscalar_sram_1rw_64x128"],
        "instances_per_logical": 8,
    },
    {
        "module_name": "meta_0_ext",
        "depth": 256,
        "width": None,
        "mask_granularity": None,
        "implementation": "custom_width_wrapper",
        "physical_macros": [],
        "wrapper": "integration/custom_mems.v",
    },
    {
        "module_name": "btb_0_ext",
        "depth": 256,
        "width": None,
        "mask_granularity": None,
        "implementation": "custom_width_wrapper",
        "physical_macros": [],
        "wrapper": "integration/custom_mems.v",
    },
    {
        "module_name": "pht_ext",
        "depth": 1024,
        "width": None,
        "mask_granularity": None,
        "implementation": "custom_width_wrapper",
        "physical_macros": [],
        "wrapper": "integration/custom_mems.v",
    },
    {
        "module_name": "data_evict_ext",
        "depth": 4,
        "width": 512,
        "mask_granularity": 8,
        "implementation": "custom_depth_wrapper",
        "physical_macros": ["superscalar_sram_1rw_8x256"],
        "instances_per_logical": 2,
        "wrapper": "integration/custom_mems.v",
        "address_mapping": "zero_extend_2bit_to_3bit",
    },
    {
        "module_name": "tag_array_0_ext",
        "depth": 64,
        "width": 112,
        "mask_granularity": 28,
        "implementation": "direct",
        "physical_macros": ["superscalar_sram_1rw_64x112"],
    },
    {
        "module_name": "data_array_banks_0_ext",
        "depth": 64,
        "width": 256,
        "mask_granularity": 64,
        "implementation": "macrocompiler_width_split",
        "physical_macros": ["superscalar_sram_1rw_64x128"],
        "instances_per_logical": 2,
    },
    {
        "module_name": "meta_array_sram_ext",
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


def _entry(inventory: dict[str, dict], name: str) -> dict:
    try:
        return inventory[name]
    except KeyError as exc:
        raise RuntimeError(f"Missing logical SRAM entry: {name}") from exc


def logical_memories(inventory: dict[str, dict]) -> list[dict]:
    """Build the physical mapping for the exact generated core profile."""
    unexpected = sorted(set(inventory) - set(LOGICAL_MEMORY_NAMES))
    if unexpected:
        raise RuntimeError(
            "Unmapped logical memories in current design: " + ", ".join(unexpected)
        )

    for name in LOGICAL_MEMORY_NAMES:
        _entry(inventory, name)
    for expected in FIXED_LOGICAL_MEMORIES:
        entry = _entry(inventory, expected["module_name"])
        for field in ("depth", "width", "mask_granularity"):
            expected_value = expected.get(field)
            if expected_value is not None and entry.get(field) != expected_value:
                raise RuntimeError(
                    f"Unexpected SRAM geometry for {expected['module_name']}: "
                    f"{field}={entry.get(field)!r}, expected {expected_value!r}"
                )

    data_banks = _entry(inventory, "data_banks_0_ext")
    if data_banks["mask_granularity"] not in (64, 128):
        raise RuntimeError(f"Unsupported data_banks_0_ext geometry: {data_banks}")

    variable = {
        "meta_0_ext": {
            (128, 32): (["superscalar_sram_1rw_256x128"], "custom_width_wrapper"),
            (248, 31): (["superscalar_sram_1rw_256x128"] * 2, "custom_width_wrapper"),
        },
        "btb_0_ext": {
            (52, 13): (["superscalar_sram_1rw_256x48", "superscalar_sram_1rw_256x8"], "custom_width_wrapper"),
            (104, 13): (["superscalar_sram_1rw_256x128"], "custom_width_wrapper"),
        },
        "pht_ext": {
            (8, 2): (["superscalar_sram_1rw_1024x8"], "custom_width_wrapper"),
            (16, 2): (["superscalar_sram_1rw_1024x8"] * 2, "custom_width_wrapper"),
        },
    }
    memories = []
    for expected in FIXED_LOGICAL_MEMORIES:
        name = expected["module_name"]
        if name == "data_banks_0_ext":
            memories.append({**expected, "mask_granularity": data_banks["mask_granularity"]})
            continue
        if name in ("meta_0_ext", "btb_0_ext", "pht_ext"):
            entry = _entry(inventory, name)
            key = (entry["width"], entry["mask_granularity"])
            try:
                physical_macros, implementation = variable[name][key]
            except KeyError as exc:
                raise RuntimeError(f"Unsupported {name} geometry: {entry}") from exc
            memories.append({
                **expected,
                "width": entry["width"],
                "mask_granularity": entry["mask_granularity"],
                "physical_macros": physical_macros,
                "implementation": implementation,
            })
            continue
        memories.append(expected)
    return memories


def read_inventory(metadata_path: Path) -> dict[str, dict]:
    if not metadata_path.is_file():
        raise RuntimeError(f"Missing logical SRAM metadata: {metadata_path}")
    entries = json.loads(metadata_path.read_text())
    return {entry["module_name"]: entry for entry in entries}


def validate_logical_inventory(metadata_path: Path) -> list[dict]:
    """Validate invariant names and return the profile-specific mapping."""
    return logical_memories(read_inventory(metadata_path))


def logical_memory_map(metadata_path: Path, memories: list[dict]) -> dict:
    actual = read_inventory(metadata_path)
    mapped = []
    total_physical_instances = 0
    for expected in memories:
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


def custom_wrapper(memory: dict) -> str:
    """Emit a wrapper for a logical shape that MacroCompiler cannot tile."""
    width = memory["width"]
    depth = memory["depth"]
    mask_granularity = memory["mask_granularity"]
    addr_width = max(1, (depth - 1).bit_length())
    mask_width = width // mask_granularity
    lines = [
        f"module {memory['module_name']} (",
        f"  input [{addr_width - 1}:0] RW0_addr,",
        "  input RW0_clk, RW0_en, RW0_wmode,",
        f"  input [{width - 1}:0] RW0_wdata,",
        f"  input [{mask_width - 1}:0] RW0_wmask,",
        f"  output [{width - 1}:0] RW0_rdata",
        ");",
    ]
    low_bit = 0
    macro_names = memory["physical_macros"] * memory.get("instances_per_logical", 1)
    for index, macro_name in enumerate(macro_names):
        spec = next(spec for spec in SPECS if spec[0] == macro_name)
        macro_depth, macro_width = spec[1], spec[2]
        logical_width = min(macro_width, width - low_bit)
        if logical_width <= 0:
            raise RuntimeError(f"Physical mapping exceeds {memory['module_name']} width")
        macro_addr_width = max(1, (macro_depth - 1).bit_length())
        if macro_addr_width == addr_width:
            addr_expr = "RW0_addr"
        elif macro_addr_width > addr_width:
            addr_expr = f"{{{{{macro_addr_width - addr_width}{{1'b0}}}}, RW0_addr}}"
        else:
            raise RuntimeError(f"Physical macro depth is too small for {memory['module_name']}")
        data_expr = f"RW0_wdata[{low_bit + logical_width - 1}:{low_bit}]"
        if logical_width < macro_width:
            data_expr = f"{{{{{macro_width - logical_width}{{1'b0}}}}, {data_expr}}}"
        lines.extend([
            f"  wire [{macro_width - 1}:0] macro_d_{index} = {data_expr};",
            f"  wire [{macro_width - 1}:0] macro_q_{index};",
            f"  wire [{macro_width - 1}:0] macro_bweb_{index};",
            "  genvar bit_%d;" % index,
            "  generate",
            f"    for (bit_{index} = 0; bit_{index} < {macro_width}; bit_{index} = bit_{index} + 1) begin: mask_{index}",
            f"      if ({low_bit} + bit_{index} < {width}) begin",
            f"        assign macro_bweb_{index}[bit_{index}] = ~RW0_wmask[({low_bit} + bit_{index}) / {mask_granularity}];",
            "      end else begin",
            f"        assign macro_bweb_{index}[bit_{index}] = 1'b1;",
            "      end",
            "    end",
            "  endgenerate",
            f"  {macro_name} macro_{index} (",
            f"    .A({addr_expr}), .CLK(RW0_clk), .CEB(~RW0_en), .WEB(~RW0_wmode),",
            f"    .D(macro_d_{index}), .Q(macro_q_{index}), .BWEB(macro_bweb_{index}),",
            f"    .RTSEL(2'b{TEST_PIN_DEFAULTS.get(macro_name, (0, 0))[0]:02b}),",
            f"    .WTSEL(2'b{TEST_PIN_DEFAULTS.get(macro_name, (0, 0))[1]:02b})",
            "  );",
            f"  assign RW0_rdata[{low_bit + logical_width - 1}:{low_bit}] = macro_q_{index}[{logical_width - 1}:0];",
        ])
        low_bit += logical_width
    if low_bit != width:
        raise RuntimeError(f"Physical mapping does not cover {memory['module_name']} width")
    lines.append("endmodule")
    return "\n".join(lines)


def write_custom_wrapper(root: Path, memories: list[dict]) -> None:
    custom = [memory for memory in memories if memory.get("wrapper")]
    text = "// Generated from the selected core's logical SRAM inventory.\n"
    text += "\n\n".join(custom_wrapper(memory) for memory in custom) + "\n"
    (root / "integration" / "custom_mems.v").write_text(text)


def write_integration_files(
    root: Path, metadata_path: Path, specs: list[dict], memories: list[dict]
) -> None:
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
    memory_map = logical_memory_map(metadata_path, memories)
    (root / "memory_map.json").write_text(json.dumps(memory_map, indent=2) + "\n")
    write_custom_wrapper(root, memories)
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
    memories = validate_logical_inventory(metadata_path)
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
            memories,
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

    write_integration_files(root, metadata_path, specs, memories)
    marker.write_text("compiler outputs, MDF and TT model list validated\n")
    print(f"Generated and validated {len(SPECS)} TSMC28 macros under {root}")


if __name__ == "__main__":
    main()
