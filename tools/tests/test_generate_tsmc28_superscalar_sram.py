"""Check profile geometry and masked writes without a foundry compiler license."""

import copy
import json
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import generate_tsmc28_superscalar_sram as sram


def inventory(profile):
    shapes = [
        ("tag_array_ext", 64, 80, 20),
        ("data_banks_0_ext", 64, 1024, 64),
        ("meta_0_ext", 256, 128, 32),
        ("btb_0_ext", 256, 52, 13),
        ("pht_ext", 1024, 8, 2),
        ("data_evict_ext", 4, 512, 8),
        ("tag_array_0_ext", 64, 112, 28),
        ("data_array_banks_0_ext", 64, 256, 64),
        ("meta_array_sram_ext", 64, 8, 2),
        ("mem_ext", 512, 64, 8),
    ]
    result = {
        name: dict(module_name=name, depth=depth, width=width,
                   mask_granularity=mask, hierarchy=[f"top.{name}"])
        for name, depth, width, mask in shapes
    }
    if profile == "mega":
        for name, width, mask in [
            ("data_banks_0_ext", 1024, 128), ("meta_0_ext", 248, 31),
            ("btb_0_ext", 104, 13), ("pht_ext", 16, 2),
        ]:
            result[name].update(width=width, mask_granularity=mask)
    return result


def macro_model(name, depth, width):
    addr_bits = (depth - 1).bit_length()
    return f"""
module {name}(input [{addr_bits - 1}:0] A, input CLK, CEB, WEB,
  input [{width - 1}:0] D, BWEB, output reg [{width - 1}:0] Q,
  input [1:0] RTSEL, WTSEL);
  reg [{width - 1}:0] mem [0:{depth - 1}];
  integer bit_idx;
  always @(posedge CLK) if (!CEB) begin
    if (!WEB) begin
      for (bit_idx = 0; bit_idx < {width}; bit_idx = bit_idx + 1)
        if (!BWEB[bit_idx]) mem[A][bit_idx] <= D[bit_idx];
    end else Q <= mem[A];
  end
endmodule
"""


def wrapper_probe(memory, index):
    name, width, depth, granularity = (
        memory[key] for key in ("module_name", "width", "depth", "mask_granularity")
    )
    return f"""
module probe_{index}(output reg done = 0);
  localparam W = {width}, D = {depth}, G = {granularity}, M = W / G;
  reg clk = 0;
  always #5 clk = ~clk;
  reg [$clog2(D)-1:0] addr = 0;
  reg en = 0, wmode = 0;
  reg [W-1:0] wdata = 0, expected = 0;
  reg [M-1:0] wmask = 0;
  wire [W-1:0] rdata;
  {name} dut(.RW0_addr(addr), .RW0_clk(clk), .RW0_en(en),
    .RW0_wmode(wmode), .RW0_wdata(wdata), .RW0_wmask(wmask), .RW0_rdata(rdata));
  task write_word(input integer a, input [W-1:0] data,
                  input [M-1:0] mask, input enable);
    @(negedge clk); addr = a; wdata = data; wmask = mask; en = enable; wmode = 1;
    @(posedge clk); #1;
  endtask
  task check_word(input integer a, input [W-1:0] data);
    @(negedge clk); addr = a; en = 1; wmode = 0;
    @(posedge clk); #1;
    if (rdata !== data) $fatal(1, "{name} addr=%0d expected=%h got=%h", a, data, rdata);
  endtask
  integer lane;
  initial begin
    write_word(0, '1, '1, 1);
    write_word(D-1, '0, '1, 1);
    for (lane = 0; lane < M; lane = lane + 1) begin
      write_word(D-1, '1, {{{{(M-1){{1'b0}}}}, 1'b1}} << lane, 1);
      expected[lane * G +: G] = '1;
      check_word(D-1, expected);
    end
    // A zero mask and disabled chip must both preserve every written bit.
    write_word(D-1, '0, '0, 1);
    check_word(D-1, expected);
    write_word(D-1, '0, '1, 0);
    check_word(D-1, expected);
    for (lane = 0; lane < M; lane = lane + 1) begin
      write_word(D-1, '0, {{{{(M-1){{1'b0}}}}, 1'b1}} << lane, 1);
      expected[lane * G +: G] = '0;
      check_word(D-1, expected);
    end
    check_word(0, '1);
    done = 1;
  end
endmodule
"""


class Tsmc28MappingTest(unittest.TestCase):
    def test_profile_geometry_and_instance_totals(self):
        for profile, total in [("baseline", 19), ("mega", 20)]:
            with self.subTest(profile=profile), tempfile.TemporaryDirectory() as tmp:
                actual = inventory(profile)
                metadata = Path(tmp) / "seq_mems.json"
                metadata.write_text(json.dumps(list(actual.values())))
                memories = sram.validate_logical_inventory(metadata)
                mapping = sram.logical_memory_map(metadata, memories)
                self.assertEqual(mapping["physical_macro_instances_total"], total)
                for memory in memories:
                    for field in ("depth", "width", "mask_granularity"):
                        self.assertEqual(memory[field], actual[memory["module_name"]][field])

    def test_unmapped_missing_and_unsupported_memories_fail(self):
        original = inventory("mega")
        for kind in ("unmapped", "missing", "unsupported"):
            actual = copy.deepcopy(original)
            if kind == "unmapped":
                actual["unexpected_ext"] = dict(module_name="unexpected_ext")
            elif kind == "missing":
                del actual["meta_0_ext"]
            else:
                actual["meta_0_ext"]["width"] = 256
            with self.subTest(kind=kind), self.assertRaises(RuntimeError):
                sram.logical_memories(actual)

    @unittest.skipUnless(shutil.which("iverilog") and shutil.which("vvp"), "requires Icarus Verilog")
    def test_masked_writes_across_macro_boundaries(self):
        for profile in ("baseline", "mega"):
            with self.subTest(profile=profile), tempfile.TemporaryDirectory() as tmp:
                memories = [m for m in sram.logical_memories(inventory(profile)) if m.get("wrapper")]
                text = "`timescale 1ns/1ps\n"
                text += "\n".join(macro_model(n, d, w) for n, d, w, _, _ in sram.SPECS)
                text += "\n".join(sram.custom_wrapper(m) for m in memories)
                text += "\n".join(wrapper_probe(m, i) for i, m in enumerate(memories))
                text += "module tb; wire [3:0] done;\n"
                text += "\n".join(f"probe_{i} p{i}(done[{i}]);" for i in range(4))
                text += '\ninitial begin wait (&done); $display("PASS"); $finish; end\n'
                text += 'initial begin #100000; $fatal(1, "timeout"); end\nendmodule\n'
                source, binary = Path(tmp) / "test.sv", Path(tmp) / "simv"
                source.write_text(text)
                subprocess.run(["iverilog", "-g2012", "-s", "tb", "-o", str(binary), str(source)],
                               check=True, capture_output=True, text=True)
                result = subprocess.run(["vvp", str(binary)], check=True, capture_output=True, text=True)
                self.assertIn("PASS", result.stdout)


if __name__ == "__main__":
    unittest.main()
