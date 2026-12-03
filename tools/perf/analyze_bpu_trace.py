#!/usr/bin/env python3
"""Validate passive BPU traces and compare committed-branch predictor models."""
import argparse
from collections import Counter, defaultdict, deque
import heapq
import itertools
import json
from pathlib import Path
import re

from analyze_vcs_counters import SCHEMA, ratio


FILES = ("bpu", "gshare", "bruunit", "rob")


def read_events(path, partial=False):
    previous = -1
    with path.open() as stream:
        for number, line in enumerate(stream, 1):
            if partial and not line.endswith("\n"):
                break
            words = line.split()
            try:
                fields = dict(word.split("=", 1) for word in words[1:])
                if len(fields) != len(words) - 1:
                    raise ValueError("duplicate field")
                event = {key: int(value, 16) if value.startswith("0x") else int(value)
                         for key, value in fields.items()}
                if event["time"] < previous:
                    raise ValueError("time moved backwards")
                previous = event["time"]
            except (ValueError, KeyError) as exc:
                raise ValueError(f"{path}:{number}: malformed trace: {line.strip()}") from exc
            yield dict(event, kind=words[0], source=path.stem)


def saturate(value, taken):
    return min(3, value + 1) if taken else max(0, value - 1)


def update_row(row, slot, taken):
    shift = 2 * slot
    return (row & ~(3 << shift)) | (saturate((row >> shift) & 3, taken) << shift)


def committed_counts(records, multi_cycles=0):
    c = Counter(dict.fromkeys(SCHEMA["bpu_commit"], 0))
    c["multi_cfi_commit_cycles"] = multi_cycles
    for r in records:
        c["cfi_commits"] += 1
        c["cfi_training_selected"] += r["selected"]
        if r["type"] != 1:
            continue
        c["conditional_commits"] += 1
        c["taken_conditional_commits"] += r["taken"]
        c["conditional_training_selected"] += r["selected"]
        c["conditional_training_omitted"] += not r["selected"]
        if not r.get("native_known", r["known"]):
            c["conditional_without_snapshot"] += 1
            continue
        c["conditional_with_snapshot"] += 1
        p, slot = r.get("native_prediction", r["prediction"]), r["slot"]
        bit = 1 << slot
        raw = bool(p["raw_taken"] & bit)
        s2 = bool(p["taken"] and p["slot"] == slot)
        correct, final_correct = raw == bool(r["taken"]), s2 == bool(r["taken"])
        c["raw_direction_correct"] += correct
        c["s2_direction_correct"] += final_correct
        c["raw_correct_s2_wrong"] += correct and not final_correct
        c["raw_wrong_s2_correct"] += not correct and final_correct
        hit, branch = bool(p["btb_hits"] & bit), bool(p["btb_branches"] & bit)
        c["btb_misses"] += not hit
        c["btb_type_misses"] += hit and not branch
        if correct and not final_correct:
            if not r["taken"]:
                key = "other_adoption_losses"
            elif not hit:
                key = "raw_correct_taken_btb_miss"
            elif not branch:
                key = "raw_correct_taken_type_miss"
            elif not p["mask"] & bit:
                key = "raw_correct_taken_fetch_masked"
            else:
                key = "raw_correct_taken_not_selected"
            c[key] += 1
    return dict(c)


def accuracy_metrics(records):
    conditional = [r for r in records if r["type"] == 1]
    known = [r for r in conditional if r["known"]]
    raw_correct = sum(bool(r["prediction"]["raw_taken"] & (1 << r["slot"])) == bool(r["taken"]) for r in known)
    final_correct = sum(r["predicted"] == r["taken"] for r in conditional)
    return {"committed_conditionals": len(conditional),
            "raw_gshare_accuracy": ratio(raw_correct, len(known)),
            "raw_snapshot_coverage": ratio(len(known), len(conditional)),
            "native_snapshot_coverage": ratio(sum(r.get("native_known", r["known"]) for r in conditional), len(conditional)),
            "actual_uop_direction_accuracy": ratio(final_correct, len(conditional))}


def instruction_sizes(disassembly):
    result = {}
    for line in disassembly.splitlines():
        match = re.match(r"\s*([0-9a-fA-F]+):\s+([0-9a-fA-F]{4}|[0-9a-fA-F]{8})\s+", line)
        if match:
            result[int(match[1], 16)] = len(match[2]) // 2
    return result


def branch_breakdown(records):
    by_pc = defaultdict(list)
    for r in records:
        if r["type"] == 1:
            by_pc[r["pc"]].append(r)
    rows = []
    for pc, branches in by_pc.items():
        counts = committed_counts(branches)
        errors = sum(r["predicted"] != r["taken"] for r in branches)
        rows.append(dict(pc=hex(pc), slot=branches[0]["slot"],
                         instruction=hex(branches[0]["inst"]), actual_direction_errors=errors,
                         elf_instruction_bytes=branches[0].get("instruction_bytes"),
                         counts=counts, metrics=accuracy_metrics(branches)))
    return sorted(rows, key=lambda r: r["actual_direction_errors"], reverse=True)


class TraceAnalyzer:
    def __init__(self, schema):
        self.schema = schema
        self.retained_training = schema.get("training_mode", "first_cfi_per_cycle") == "retained_cfi"
        self.rows = schema["pht_rows"]
        self.banks = schema["banks"]
        self.ftq_entries = schema.get("ftq_entries", 16)
        self.mask = self.rows - 1
        self.shift = schema["fetch_bytes"].bit_length() - 1
        self.row_mask = (1 << (2 * self.banks)) - 1
        self.memory = [0] * self.rows
        self.errors = []
        self.stats = Counter()
        self.examples = defaultdict(list)
        self.contracts = Counter()
        self.contract_events = []
        self.queries = {}
        self.live = {}
        self.resolutions = {}
        self.commits = []
        self.selected = deque()
        self.training = deque()
        self.windows = {}
        self.multi_cycles = []
        self.read_times = []
        self.writes = []
        self.updates = []
        self.serial = 0

    def check(self, condition, description, event):
        if not condition:
            self.stats["validation_errors"] += 1
            if len(self.errors) < 20:
                self.errors.append(dict(description=description, event=event))

    def example(self, kind, event):
        if len(self.examples[kind]) < 8:
            self.examples[kind].append(dict(event))

    def contract(self, kind, event):
        self.contracts[kind] += 1
        self.contract_events.append(dict(event, violation=kind))
        self.example(kind, event)

    def cycle(self, time, events):
        groups = defaultdict(list)
        for e in events:
            groups[e["source"], e["kind"]].append(e)
            self.stats[e["source"] + "." + e["kind"]] += 1
        for e in groups["bpu", "BEGIN"]:
            ident = e["id"] + 1  # Controller increments ID at this edge.
            self.check(ident not in self.windows, "duplicate window begin", e)
            self.windows[ident] = dict(begin=time, end=None)
        for e in groups["bpu", "END"]:
            self.check(e["id"] in self.windows, "window end without begin", e)
            if e["id"] in self.windows:
                self.windows[e["id"]]["end"] = time

        # BRU and retirement see the pre-edge FTQ generation and shadow state.
        for e in groups["bruunit", "R"]:
            generation = self.live.get(e["ftq"] % self.ftq_entries)
            if generation is not None and generation["ftq"] != e["ftq"]:
                generation = None
            self.resolutions[e["rob"]] = dict(e, generation=generation)
        commits = sorted(groups["rob", "C"], key=lambda e: e["lane"])
        if len(commits) > 1:
            self.multi_cycles.append(time)
        for lane, e in enumerate(commits):
            resolution = self.resolutions.pop(e["rob"], None)
            self.check(resolution is not None, "committed CFI has no BRU resolution", e)
            if resolution is None:
                continue
            self.check(all(resolution[k] == e[k] for k in ("pc", "ftq", "taken")), "commit/BRU identity or outcome mismatch", e)
            generation = resolution["generation"]
            prediction = generation.get("prediction") if generation else None
            known = bool(prediction and prediction["ftq"] == e["ftq"] and
                         prediction["pc"] >> self.shift == e["pc"] >> self.shift and
                         prediction["raw_valid"] & (1 << e["slot"]))
            live = self.live.get(e["ftq"] % self.ftq_entries)
            native_prediction = live.get("prediction") if live else None
            native_known = bool(native_prediction and native_prediction["ftq"] == e["ftq"] and
                                native_prediction["pc"] >> self.shift == e["pc"] >> self.shift and
                                native_prediction["raw_valid"] & (1 << e["slot"]))
            if known and (live is None or live["serial"] != generation["serial"]):
                self.contract("ftq_generation_reused_before_cfi_commit", dict(
                    e, original_generation=generation["serial"],
                    replacement_generation=live["serial"] if live else None,
                    replacement_ftq=live["ftq"] if live else None,
                    replacement_pc=live["pc"] if live else None))
            self.check(e["slot"] == ((e["pc"] >> 1) & (self.banks - 1)), "committed slot disagrees with PC", e)
            selected = self.retained_training or lane == 0
            record = dict(e, selected=selected, predicted=resolution["predicted"],
                          known=known, prediction=prediction,
                          native_known=native_known, native_prediction=native_prediction,
                          generation=generation["serial"] if generation else None)
            self.commits.append(record)
            if selected:
                self.selected.append(record)

        # S2 belongs to the existing allocation; simultaneous S1 is younger.
        for e in groups["bpu", "P"]:
            generation = self.live.get(e["ftq"] % self.ftq_entries)
            self.check(generation is not None and generation["ftq"] == e["ftq"], "S2 has no matching allocation", e)
            if generation is None:
                continue
            self.check(generation["pc"] == e["pc"] and generation["ghr"] == e["ghr"], "S1/S2 PC or history mismatch", e)
            generation["prediction"] = e
            if e["raw_valid"]:
                query = generation.get("query")
                self.check(query is not None, "GShare response lacks accepted read", e)
                if query:
                    index = (e["meta"] >> self.schema["meta_index_shift"]) & self.mask
                    self.check(index == query["index"], "GShare response index differs from lookup", e)
                    self.check(e["meta"] & self.row_mask == query["expected_row"], "GShare response counters differ from PHT read", e)
                    raw = sum(((e["meta"] >> (2 * b + 1)) & 1) << b for b in range(self.banks))
                    self.check(raw == e["raw_taken"], "GShare raw prediction differs from counter MSBs", e)

        for e in groups["bpu", "A"]:
            query = self.queries.pop((e["ftq"], e["pc"]), None)
            self.check(query is not None, "allocation lacks accepted query", e)
            if query:
                self.check(e["ghr"] == query["ghr"], "query/S1 history mismatch", e)
            self.serial += 1
            self.live[e["ftq"] % self.ftq_entries] = dict(e, serial=self.serial, query=query)

        bpu_queries, reads = groups["bpu", "Q"], groups["gshare", "Q"]
        self.check(len(bpu_queries) == len(reads), "BPU lookup and GShare read count differ", dict(time=time))
        for e, read in zip(bpu_queries, reads):
            self.check(e["pc"] == read["pc"], "BPU/GShare lookup PC mismatch", read)
            self.check(read["index"] == (((read["pc"] >> self.shift) ^ read["ghr"]) & self.mask), "GShare lookup hash mismatch", read)
            self.queries[e["ftq"], e["pc"]] = dict(read, expected_row=self.memory[read["index"]])
            self.read_times.append(time)

        # A read samples the old row. Actual writes become visible next cycle.
        for e in groups["gshare", "W"]:
            self.check(bool(self.training), "PHT write lacks conditional FTQ update", e)
            selected = self.training.popleft() if self.training else None
            if selected:
                self.check(e["slot"] == selected["slot"] and e["taken"] == selected["taken"], "PHT write slot/outcome mismatch", e)
                if selected["known"]:
                    if e["meta"] != selected["prediction"]["meta"]:
                        self.contract("gshare_training_meta_replaced", dict(
                            e, branch_pc=selected["pc"], expected_meta=selected["prediction"]["meta"],
                            expected_index=(selected["prediction"]["meta"] >> self.schema["meta_index_shift"]) & self.mask))
                        expected_index = (selected["prediction"]["meta"] >> self.schema["meta_index_shift"]) & self.mask
                        if expected_index != e["index"]:
                            self.contract("gshare_training_index_replaced", dict(
                                e, branch_pc=selected["pc"], expected_index=expected_index))
            self.check(e["data"] == update_row(e["base"], e["slot"], e["taken"]), "PHT write is not a one-counter saturating update", e)
            old = self.memory[e["index"]]
            clobbered = 0
            if e["base"] != old:
                self.stats["stale_training_base_rows"] += 1
                self.stats["stale_selected_counters"] += ((e["base"] >> (2 * e["slot"])) & 3) != ((old >> (2 * e["slot"])) & 3)
                clobbered = sum(b != e["slot"] and ((e["data"] >> (2*b)) & 3) != ((old >> (2*b)) & 3) for b in range(self.banks))
                self.stats["writes_clobbering_other_banks"] += clobbered != 0
                self.stats["other_bank_counters_clobbered"] += clobbered
                self.example("stale_training_base", dict(e, previous_row=old, pc=selected["pc"] if selected else None))
            self.memory[e["index"]] = e["data"]
            self.writes.append(dict(e, stale_base=e["base"] != old, clobbered=clobbered))

        for e in groups["bpu", "U"]:
            self.updates.append(e)
            self.check(bool(self.selected), "FTQ update lacks selected committed CFI", e)
            if not self.selected:
                continue
            selected = self.selected.popleft()
            self.check(selected["time"] < time, "FTQ update did not follow commit", e)
            self.check(e["pc"] >> self.shift == selected["pc"] >> self.shift and
                       e["slot"] == selected["slot"] and e["taken"] == selected["taken"] and
                       e["conditional"] == (selected["type"] == 1), "FTQ update identity/outcome mismatch", e)
            if selected["prediction"]:
                if e["composed_meta"] != selected["prediction"]["composed_meta"]:
                    self.contract("ftq_training_meta_replaced", dict(
                        e, branch_pc=selected["pc"], branch_ftq=selected["ftq"],
                        expected_composed_meta=selected["prediction"]["composed_meta"]))
            if e["conditional"]:
                self.training.append(selected)

    def finish(self, counter_report=None, iteration_call_pc=None, partial=False, sizes=None):
        for r in self.commits:
            if sizes is not None:
                r["instruction_bytes"] = sizes.get(r["pc"])
            r["window_id"] = next((i for i, w in self.windows.items() if w["end"] is not None and w["begin"] < r["time"] <= w["end"]), None)
        iterations = Counter()
        for r in self.commits:
            if r["window_id"] is not None:
                if iteration_call_pc is not None and r["pc"] == iteration_call_pc:
                    iterations[r["window_id"]] += 1
                r["iteration"] = iterations[r["window_id"]]
        reports = []
        for ident, w in sorted(self.windows.items()):
            if w["end"] is None:
                self.check(partial, "incomplete trace window", dict(id=ident))
                continue
            records = [r for r in self.commits if r["window_id"] == ident]
            counts = committed_counts(records, sum(w["begin"] < t <= w["end"] for t in self.multi_cycles))
            report = dict(id=ident, times=w, counts=counts, metrics=accuracy_metrics(records))
            inside = lambda e: w["begin"] < e["time"] <= w["end"]
            writes = [e for e in self.writes if inside(e)]
            updates = [e for e in self.updates if inside(e)]
            physical = dict(lookup_reads=sum(w["begin"] < t <= w["end"] for t in self.read_times),
                            training_writes=len(writes), training_write_bypass_hits=sum(e["bypass"] for e in writes))
            sent = dict(updates_sent=len(updates), conditional_updates_sent=sum(e["conditional"] for e in updates))
            report["physical_training"] = dict(physical, **sent,
                stale_training_base_rows=sum(e["stale_base"] for e in writes),
                writes_clobbering_other_banks=sum(bool(e["clobbered"]) for e in writes),
                other_bank_counters_clobbered=sum(e["clobbered"] for e in writes))
            report["predictor_contract_violations"] = dict(Counter(e["violation"] for e in self.contract_events if inside(e)))
            report["top_branch_pcs"] = branch_breakdown(records)[:20]
            if sizes is not None:
                report["masked_losses_by_elf_instruction_bytes"] = {
                    str(size): committed_counts([r for r in records if r.get("instruction_bytes") == size])["raw_correct_taken_fetch_masked"]
                    for size in (2, 4, None)
                }
            report["by_slot"] = {str(slot): accuracy_metrics([r for r in records if r["slot"] == slot]) for slot in range(self.banks)}
            report["uop_vs_s2_direction_disagreements"] = sum(
                r["known"] and r["predicted"] != bool(r["prediction"]["taken"] and r["prediction"]["slot"] == r["slot"])
                for r in records if r["type"] == 1)
            if counter_report:
                native = next((v for v in counter_report["windows"] if v["id"] == ident), None)
                self.check(native is not None, "trace window absent in counter report", dict(id=ident))
                if native:
                    for key, value in counts.items():
                        actual = native["counts"].get("bpu_commit", {}).get(key)
                        self.check(actual == value, "native/trace counter mismatch: " + key, dict(id=ident, trace=value, native=actual))
                    # These three stages cross window boundaries at different cycles.
                    report["native_training"] = {k: native["counts"].get(k) for k in ("bpu_training", "bpu_gshare")}
                    for scope, expected in (("bpu_gshare", physical), ("bpu_training", sent)):
                        if scope in native["counts"]:
                            for key, value in expected.items():
                                self.check(value == native["counts"][scope].get(key), "native/trace physical counter mismatch: " + scope + "." + key,
                                           dict(id=ident, trace=value, native=native["counts"][scope].get(key)))
            if iteration_call_pc is not None:
                report["iterations"] = {str(i): accuracy_metrics([r for r in records if r.get("iteration") == i]) for i in sorted({r.get("iteration") for r in records})}
            reports.append(report)
        self.check(bool(reports) or partial, "no complete trace windows", {})
        return {"schema_version": 1, "valid": not self.errors and not partial and bool(counter_report and counter_report.get("valid")),
                "training_mode": self.schema.get("training_mode", "first_cfi_per_cycle"),
                "pending_at_trace_end": {"retained_cfi_updates": len(self.selected), "conditional_pht_writes": len(self.training)},
                "partial": partial, "errors": self.errors, "validation": dict(self.stats),
                "predictor_contracts_valid": not self.contracts,
                "predictor_contract_violations": dict(self.contracts),
                "examples": dict(self.examples), "windows": reports,
                "iteration_call_pc": hex(iteration_call_pc) if iteration_call_pc is not None else None,
                "models": software_models(self.commits, self.schema),
                "model_assumptions": "Committed-path, immediate serialized counter updates, zero-initialized 2-bit counters; oracle resolved history, no wrong-path execution or BTB gating. These are diagnostic comparisons, not an exact speculative RTL model or a guaranteed upper bound."}


def software_models(records, schema):
    configurations = [("bimodal_1024x4", "bimodal", 1024, False, 10),
                      ("gshare_1024x4_branch_history", "branch", 1024, False, 10),
                      ("gshare_1024x4_block_history", "block", 1024, False, 10),
                      ("gshare_1024x4_block_selected_training", "block", 1024, True, 10),
                      ("gshare_1024x4_history6", "branch", 1024, False, 6),
                      ("gshare_1024x4_history8", "branch", 1024, False, 8),
                      ("gshare_4096x4_history10", "branch", 4096, False, 10),
                      ("gshare_16384x4_history10", "branch", 16384, False, 10),
                      ("gshare_4096x4_branch_history", "branch", 4096, False, 12),
                      ("gshare_16384x4_branch_history", "branch", 16384, False, 14),
                      ("actual_index_serial_all_training", "actual", schema["pht_rows"], False, 10),
                      ("actual_index_serial_selected_training", "actual", schema["pht_rows"], True, 10)]
    result = {}
    banks = schema["banks"]
    shift = schema["fetch_bytes"].bit_length() - 1
    for name, mode, rows, selected_only, history_bits in configurations:
        table = [0] * (rows * banks)
        history = 0
        block_history = {}
        totals = defaultdict(Counter)
        for r in records:
            if r["type"] != 1:
                continue
            if mode == "actual" and not r["known"]:
                continue
            if mode == "actual":
                index = (r["prediction"]["meta"] >> schema["meta_index_shift"]) & (rows - 1)
            elif mode == "bimodal":
                index = (r["pc"] >> shift) & (rows - 1)
            else:
                h = block_history.setdefault(r["generation"], history) if mode == "block" else history
                index = ((r["pc"] >> shift) ^ h) & (rows - 1)
            address = index * banks + r["slot"]
            predicted = table[address] >= 2
            keys = ["whole_run"]
            if r["window_id"] is not None:
                keys += ["window_" + str(r["window_id"]), "window_%s_iteration_%s" % (r["window_id"], r.get("iteration", 0))]
            for key in keys:
                totals[key]["branches"] += 1
                totals[key]["correct"] += predicted == bool(r["taken"])
            if not selected_only or r["selected"]:
                table[address] = saturate(table[address], r["taken"])
            history = ((history << 1) | r["taken"]) & ((1 << history_bits) - 1)
        result[name] = {key: ratio(c["correct"], c["branches"]) for key, c in totals.items()}
    return result


def analyze(trace, schema, counter_report=None, iteration_call_pc=None, partial=False, sizes=None):
    if schema["banks"] != 4 or schema["fetch_bytes"] != 8:
        raise ValueError("This emitted trace contract currently supports four fetch banks")
    analyzer = TraceAnalyzer(schema)
    streams = [read_events(trace / (name + ".trace"), partial) for name in FILES]
    merged = heapq.merge(*streams, key=lambda e: e["time"])
    for time, events in itertools.groupby(merged, key=lambda e: e["time"]):
        analyzer.cycle(time, list(events))
    return analyzer.finish(counter_report, iteration_call_pc, partial, sizes)


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--trace", type=Path, required=True)
    ap.add_argument("--schema", type=Path, required=True)
    ap.add_argument("--counters", type=Path)
    ap.add_argument("--iteration-call-pc", type=lambda v: int(v, 0))
    ap.add_argument("--disassembly", type=Path, help="objdump -d of the hashed workload ELF; uop instructions may be expanded RVC")
    ap.add_argument("--partial", action="store_true", help="incomplete observations never pass validation")
    ap.add_argument("--json", type=Path, required=True)
    args = ap.parse_args()
    schema = json.loads(args.schema.read_text())
    counters = json.loads(args.counters.read_text()) if args.counters else None
    sizes = instruction_sizes(args.disassembly.read_text()) if args.disassembly else None
    report = analyze(args.trace, schema, counters, args.iteration_call_pc, args.partial, sizes)
    args.json.write_text(json.dumps(report, indent=2) + "\n")
    print("Trace/counter validation:", "PASS" if report["valid"] else "FAIL/PARTIAL")
    print("Predictor lifetime/meta contracts:", "PASS" if report["predictor_contracts_valid"] else "FAIL (observed DUT findings)")
    print(json.dumps({"validation": report["validation"], "errors": report["errors"],
                      "predictor_contract_violations": report["predictor_contract_violations"],
                      "windows": report["windows"], "models": report["models"]}, indent=2))
    return 0 if report["valid"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
