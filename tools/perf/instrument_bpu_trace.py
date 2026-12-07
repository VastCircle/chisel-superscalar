#!/usr/bin/env python3
"""Copy an emitted perf-counter design and add passive, plusarg-gated SV monitors.

The generated-signal contract is checked before writing. Removing only the
marked monitor blocks must reproduce the source Verilog byte for byte.
"""
import argparse
import hashlib
import json
from pathlib import Path
import re
import shutil


def sha(data):
    return hashlib.sha256(data).hexdigest()


def instrument(source):
    modules = {}
    for name in ("BPU", "GShare", "Rob", "BruUnit"):
        matches = list(re.finditer(r"^module " + name + r"\b.*?^endmodule", source, re.M | re.S))
        if len(matches) != 1:
            raise ValueError(f"Expected one emitted {name} module, got {len(matches)}")
        modules[name] = matches[0].group()
    clean = {n: re.sub(r"//[^\n]*", "", text) for n, text in modules.items()}
    banks = 1 + max(map(int, re.findall(r"io_resp_preds_(\d+)_taken", clean["GShare"])))
    lanes = 1 + max(map(int, re.findall(r"io_commit_(\d+)_valid", clean["Rob"])))
    memory = re.search(r"\bpht_(\d+)x(\d+)\b", clean["GShare"])
    if not memory or int(memory[2]) != 2 * banks:
        raise ValueError("Cannot identify GShare PHT dimensions")
    rows = int(memory[1])
    ftq_width = re.search(r"input\s+\[(\d+):0\]\s+io_from_ftq_ftq_ptr_value\b", clean["BPU"])
    if not ftq_width:
        raise ValueError("Cannot identify FTQ pointer width")
    ftq_entries = 1 << (int(ftq_width[1]) + 1)
    fetch_bytes = 2 * banks
    if fetch_bytes & (fetch_bytes - 1) or rows & (rows - 1):
        raise ValueError("Trace model requires power-of-two fetch and PHT dimensions")

    blocks = []
    for name in modules:
        def sig(value):
            if not re.search(r"\b" + re.escape(value) + r"\b", clean[name]):
                raise ValueError(f"Missing emitted signal {name}.{value}")
            return value

        def pack(prefix, suffix=""):
            return "{" + ", ".join(sig(f"{prefix}{i}{suffix}") for i in reversed(range(banks))) + "}"

        def ptr(prefix):
            return "{" + sig(prefix + "_flag") + ", " + sig(prefix + "_value") + "}"

        def field(key, expression, hexadecimal=False):
            return key, expression, "0x%h" if hexadecimal else "%0d"

        def event(kind, condition, fields):
            fmt = kind + " time=%0t " + " ".join(k + "=" + f for k, _, f in fields)
            args = ", ".join(["$time"] + [e for _, e, _ in fields])
            return f'    if ({condition}) $fdisplay(bp_trace_fd, "{fmt}", {args});\n'

        events = ""
        if name == "BPU":
            for kind, stage in (("A", 1), ("P", 2)):
                fields = [field("ftq", ptr(f"s{stage}_ftq_ptr")),
                          field("pc", sig(f"s{stage}_pc"), True),
                          field("ghr", sig(f"s{stage}_ghr"), True)]
                if stage == 2:
                    fields += [field("mask", sig("s2_mask"), True),
                               field("raw_valid", pack("_GShareWrapper_io_resp_preds_", "_valid"), True),
                               field("raw_taken", pack("_GShareWrapper_io_resp_preds_", "_taken"), True),
                               field("btb_hits", pack("_L1BTBWrapper_io_resp_preds_", "_valid"), True),
                               field("btb_branches", pack("_L1BTBWrapper_io_resp_preds_", "_is_br"), True),
                               field("taken", sig("s2_selected_pred_taken")),
                               field("slot", sig("s2_selected_pred_cfi_idx_bits")),
                               field("meta", sig("_GShareWrapper_io_meta"), True),
                               field("composed_meta", sig("io_to_ftq_s2_bits_stage2_meta"), True)]
                events += event(kind, sig(f"s{stage}_fire"), fields)
            events += event("Q", sig("s0_fire"), [
                field("ftq", ptr("io_from_ftq_ftq_ptr")), field("pc", sig("s0_pc"), True)])
            events += event("U", sig("io_from_ftq_update_valid") + " && " + sig("io_from_ftq_update_bits_is_commit_update"), [
                field("pc", sig("io_from_ftq_update_bits_pc"), True),
                field("slot", sig("io_from_ftq_update_bits_cfi_idx_bits")),
                field("conditional", sig("io_from_ftq_update_bits_cfi_is_br")),
                field("taken", sig("io_from_ftq_update_bits_cfi_taken")),
                field("composed_meta", sig("io_from_ftq_update_bits_stage2_meta"), True)])
            for kind, signal in (("BEGIN", "control__bore_clear"), ("END", "control__bore_dump")):
                events += event(kind, sig(signal), [field("id", sig("control__bore_window_id"))])
        elif name == "GShare":
            events += event("Q", sig("pht_read_valid"), [
                field("pc", sig("io_req_bits_pc"), True),
                field("ghr", sig("io_req_bits_ghr"), True), field("index", sig("s0_index"))])
            events += event("W", sig("training_write"), [
                field("index", sig("pht_write_addr")), field("slot", sig("io_update_bits_slot_idx")),
                field("taken", sig("io_update_bits_taken")), field("meta", sig("io_update_bits_meta"), True),
                field("base", pack("forwarded_old_ctrs_"), True),
                field("data", pack("pht_write_data_"), True),
                field("bypass", "(|" + sig("_write_bypass_hit_T") + ")")])
        elif name == "Rob":
            for lane in range(lanes):
                prefix = f"io_commit_{lane}_"
                eligible = " && ".join([sig(prefix + "valid"), "!" + sig(prefix + "is_walk"),
                                        sig(prefix + "is_br"), sig(prefix + "resolved")])
                events += event("C", eligible, [
                    field("lane", str(lane)), field("pc", sig(prefix + "pc"), True),
                    field("inst", sig(prefix + "inst"), True), field("ftq", ptr(prefix + "ftq_ptr")),
                    field("rob", ptr(prefix + "rob_ptr")), field("slot", sig(prefix + "cfi_idx")),
                    field("type", sig(prefix + "cfi_type")), field("taken", sig(prefix + "actual_taken"))])
        else:
            events += event("R", sig("io_req_valid"), [
                field("pc", sig("io_req_bits_uop_pc"), True), field("inst", sig("io_req_bits_uop_inst"), True),
                field("ftq", ptr("io_req_bits_uop_ftq_ptr")), field("rob", ptr("io_req_bits_uop_rob_ptr")),
                field("taken", sig("branch_taken")), field("predicted", sig("io_req_bits_uop_pred_taken")),
                field("target", sig("target_pc"), True), field("pred_target", sig("io_req_bits_uop_pred_target"), True)])

        filename = name.lower() + ".trace"
        block = f'''// BEGIN PASSIVE BPU TRACE {name}
`ifndef SYNTHESIS
  integer bp_trace_fd = 0;
  string bp_trace_dir;
  initial begin
    if ($value$plusargs("bpu-trace=%s", bp_trace_dir)) begin
      bp_trace_fd = $fopen({{bp_trace_dir, "/{filename}"}}, "w");
      if (bp_trace_fd == 0) $fatal(1, "Cannot open BPU trace for {name}");
    end
  end
  always @(posedge clock) begin
    if (bp_trace_fd != 0 && !reset) begin
{events}    end
  end
  final begin
    if (bp_trace_fd != 0) $fclose(bp_trace_fd);
  end
`endif
// END PASSIVE BPU TRACE {name}
'''
        original = modules[name]
        source = source.replace(original, original[:-len("endmodule")] + block + "endmodule", 1)
        blocks.append(block)
    training_mode = "retained_cfi" if re.search(r"^module FtqCommitTracker\b", source, re.M) else "first_cfi_per_cycle"
    return source, blocks, {"schema_version": 1, "training_mode": training_mode,
                           "banks": banks, "commit_lanes": lanes,
                           "pht_rows": rows, "fetch_bytes": fetch_bytes, "ftq_entries": ftq_entries,
                           "meta_index_shift": 2 * banks,
                           "sampling": "posedge, pre-NBA; all fields are passive reads"}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    original = (args.source / "SimTop.sv").read_text()
    modified, blocks, schema = instrument(original)
    stripped = modified
    for block in blocks:
        stripped = stripped.replace(block, "", 1)
    if stripped != original:
        raise ValueError("Trace insertion changed functional Verilog")
    args.output.mkdir(parents=True, exist_ok=False)
    (args.output / "build").mkdir()
    shutil.copytree(args.source / "build/generated-src", args.output / "build/generated-src")
    shutil.copy2(args.source / "uart_blackboxes.f", args.output / "uart_blackboxes.f")
    (args.output / "SimTop.sv").write_text(modified)
    schema.update(source_design=str(args.source.resolve()), source_sha256=sha(original.encode()),
                  instrumented_sha256=sha(modified.encode()), functional_bytes_unchanged=True)
    (args.output / "bpu-trace-schema.json").write_text(json.dumps(schema, indent=2) + "\n")
    print(json.dumps(schema, indent=2))


if __name__ == "__main__":
    main()
