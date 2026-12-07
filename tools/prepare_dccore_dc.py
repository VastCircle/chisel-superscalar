#!/usr/bin/env python3
"""Prepare the DCCoreTop RTL and technology SRAM wrappers for Design Compiler.

The Chisel-generated SyncReadMem wrapper modules are behavioral arrays. This
script removes only the named array modules that remain SRAM-backed and
replaces them with wrappers around the project's generated TSMC28 SRAM cells.
All other emitted RTL is preserved verbatim.
"""

from __future__ import annotations

import argparse
from dataclasses import dataclass, replace
from pathlib import Path
import re


@dataclass(frozen=True)
class Macro:
    name: str
    depth: int
    width: int
    low_bit: int
    high_bit: int
    rtsel: int = 0
    wtsel: int = 0


@dataclass(frozen=True)
class Memory:
    name: str
    depth: int
    width: int
    mask_granularity: int
    macros: tuple[Macro, ...]


MEMORIES = (
    Memory("tag_array_64x80", 64, 80, 20, (Macro("superscalar_sram_1rw_64x80", 64, 80, 0, 79),)),
    Memory("data_banks_64x1024", 64, 1024, 64, tuple(
        Macro("superscalar_sram_1rw_64x128", 64, 128, low, low + 127)
        for low in range(0, 1024, 128)
    )),
    Memory("meta_256x128", 256, 128, 32, (
        Macro("superscalar_sram_1rw_256x128", 256, 128, 0, 127),
    )),
    Memory("btb_256x52", 256, 52, 13, (
        Macro("superscalar_sram_1rw_256x48", 256, 48, 0, 47),
        Macro("superscalar_sram_1rw_256x8", 256, 8, 48, 51),
    )),
    Memory("pht_1024x8", 1024, 8, 2, (
        Macro("superscalar_sram_1rw_1024x8", 1024, 8, 0, 7),
    )),
    Memory("data_4x512", 4, 512, 8, (
        Macro("superscalar_sram_1rw_8x256", 8, 256, 0, 255, rtsel=2),
        Macro("superscalar_sram_1rw_8x256", 8, 256, 256, 511, rtsel=2),
    )),
    Memory("tag_array_64x112", 64, 112, 28, (
        Macro("superscalar_sram_1rw_64x112", 64, 112, 0, 111),
    )),
    Memory("data_array_banks_64x256", 64, 256, 64, (
        Macro("superscalar_sram_1rw_64x128", 64, 128, 0, 127),
        Macro("superscalar_sram_1rw_64x128", 64, 128, 128, 255),
    )),
    Memory("meta_array_sram_64x8", 64, 8, 2, (
        Macro("superscalar_sram_1rw_64x8", 64, 8, 0, 7),
    )),
)


def memories_for_config(name: str) -> tuple[Memory, ...]:
    if name == "baseline":
        return MEMORIES
    overrides = {
        "data_banks_64x1024": replace(MEMORIES[1], mask_granularity=128),
        "meta_256x128": Memory("meta_256x248", 256, 248, 31, (
            Macro("superscalar_sram_1rw_256x128", 256, 128, 0, 127),
            Macro("superscalar_sram_1rw_256x128", 256, 128, 128, 247),
        )),
        "btb_256x52": Memory("btb_256x104", 256, 104, 13, (
            Macro("superscalar_sram_1rw_256x128", 256, 128, 0, 103),
        )),
        "pht_1024x8": Memory("pht_1024x16", 1024, 16, 2, (
            Macro("superscalar_sram_1rw_1024x8", 1024, 8, 0, 7),
            Macro("superscalar_sram_1rw_1024x8", 1024, 8, 8, 15),
        )),
    }
    return tuple(overrides.get(memory.name, memory) for memory in MEMORIES)


def wrapper(memory: Memory) -> str:
    addr_width = (memory.depth - 1).bit_length()
    mask_width = memory.width // memory.mask_granularity
    lines = [
        f"module {memory.name}(",
        f"  input  [{addr_width - 1}:0] RW0_addr,",
        "  input                       RW0_en, RW0_clk, RW0_wmode,",
        f"  input  [{memory.width - 1}:0] RW0_wdata,",
        f"  output [{memory.width - 1}:0] RW0_rdata,",
        f"  input  [{mask_width - 1}:0] RW0_wmask",
        ");",
    ]
    for index, macro in enumerate(memory.macros):
        logical_width = macro.high_bit - macro.low_bit + 1
        macro_addr_width = (macro.depth - 1).bit_length()
        addr_pad = macro_addr_width - addr_width
        addr_expr = "RW0_addr" if addr_pad == 0 else f"{{{{{addr_pad}{{1'b0}}}}, RW0_addr}}"
        data_expr = f"RW0_wdata[{macro.high_bit}:{macro.low_bit}]"
        data_pad = macro.width - logical_width
        if data_pad:
            data_expr = f"{{{{{data_pad}{{1'b0}}}}, {data_expr}}}"
        lines.extend(
            [
                f"  wire [{macro.width - 1}:0] macro_q_{index};",
                f"  wire [{macro.width - 1}:0] macro_bweb_{index};",
                f"  wire [{macro.width - 1}:0] macro_d_{index} = {data_expr};",
                "  genvar bit_%d;" % index,
                "  generate",
                f"    for (bit_{index} = 0; bit_{index} < {macro.width}; bit_{index} = bit_{index} + 1) begin: mask_{index}",
                f"      if (({macro.low_bit} + bit_{index}) < {memory.width}) begin",
                f"        assign macro_bweb_{index}[bit_{index}] = ~RW0_wmask[({macro.low_bit} + bit_{index}) / {memory.mask_granularity}];",
                "      end else begin",
                f"        assign macro_bweb_{index}[bit_{index}] = 1'b1;",
                "      end",
                "    end",
                "  endgenerate",
                f"  {macro.name} macro_{index} (",
                f"    .A({addr_expr}), .CLK(RW0_clk), .CEB(~RW0_en), .WEB(~RW0_wmode),",
                f"    .D(macro_d_{index}), .Q(macro_q_{index}), .BWEB(macro_bweb_{index}),",
                f"    .RTSEL(2'b{macro.rtsel:02b}), .WTSEL(2'b{macro.wtsel:02b})",
                "  );",
                f"  assign RW0_rdata[{macro.high_bit}:{macro.low_bit}] = macro_q_{index}[{logical_width - 1}:0];",
            ]
        )
    lines.append("endmodule")
    return "\n".join(lines)


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--input", type=Path, required=True)
    parser.add_argument("--output-dir", type=Path, required=True)
    parser.add_argument("--core-config", choices=("baseline", "mega"), default="baseline")
    args = parser.parse_args()

    memories = memories_for_config(args.core_config)
    text = args.input.read_text()
    for memory in memories:
        pattern = re.compile(
            rf"(?ms)^module[ \t]+{re.escape(memory.name)}[ \t]*\(.*?^endmodule[ \t]*\n?"
        )
        text, count = pattern.subn("", text, count=1)
        if count != 1:
            raise RuntimeError(f"Expected exactly one generated behavioral module {memory.name}")

    args.output_dir.mkdir(parents=True, exist_ok=True)
    (args.output_dir / "DCCoreTop_for_dc.sv").write_text(text)
    wrappers = "\n\n".join(wrapper(memory) for memory in memories) + "\n"
    (args.output_dir / "superscalar_sram_wrappers.sv").write_text(wrappers)
    print(f"Prepared DC RTL: {args.output_dir / 'DCCoreTop_for_dc.sv'}")
    print(f"Prepared {len(memories)} {args.core_config} SRAM wrapper modules: {args.output_dir / 'superscalar_sram_wrappers.sv'}")


if __name__ == "__main__":
    main()
