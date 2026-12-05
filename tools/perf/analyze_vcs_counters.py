#!/usr/bin/env python3
"""Validate UART-window counters; report raw counts and explicitly named ratios."""
import argparse
import json
from pathlib import Path
import re


SCHEMA = {
    "core": "cycles retired_instructions retire_idle_cycles retire_full_cycles frontend_empty_cycles frontend_backpressured_cycles frontend_accepted_slots",
    "bpu": "prediction_requests s1_taken_predictions s2_overrides cfi_resolved conditional_resolved direction_mispredicts target_mispredicts total_mispredicts correct_predictions conditional_direction_correct",
    "bpu_control": "prediction_port_stall_cycles s0_fire s1_fire s2_fire s0_blocked s1_blocked s2_blocked redirect_flush predictor_reset",
    "bpu_resolution": "s2_override s2_path_changed",
    "bpu_commit": "cfi_commits conditional_commits conditional_with_snapshot conditional_without_snapshot raw_direction_correct s2_direction_correct raw_correct_s2_wrong raw_wrong_s2_correct btb_misses btb_type_misses raw_correct_taken_btb_miss raw_correct_taken_type_miss raw_correct_taken_fetch_masked raw_correct_taken_not_selected other_adoption_losses taken_conditional_commits cfi_training_selected conditional_training_selected conditional_training_omitted multi_cfi_commit_cycles",
    "bpu_training": "updates_sent conditional_updates_sent",
    "bpu_gshare": "lookup_reads training_writes training_write_bypass_hits",
    "ifu": "f0_fire f1_fire f2_fire f3_fire f0_stall f1_stall f2_stall jal_instructions jal_corrections jal_missing_predictions jal_wrong_targets jal_correct_predictions cut_younger_slots s3_stall_cycles f0_flush f1_flush f2_flush f3_flush redirect_flush icache_req_fire icache_resp_fire icache_resp_take trailing_half_save empty_packet_drop packet_instructions",
    "ifu_branch": "conditional_candidates conditional_corrections conditional_missing_predictions conditional_wrong_targets conditional_correct_predictions",
    "icache": "req_valid req_fire req_blocked resp_valid resp_fire resp_blocked s1_held s2_wait_slot s2_wait_fill probe_accepts classified tag_hits tag_misses refill_bypass array_service miss_wait existing_mshr_wait miss_allocations refill_lines tlb_wait_cycles array_wait_cycles mshr_slot_wait_cycles refill_wait_cycles",
    "ibuffer": "cycles input_valid input_ready input_fire input_instructions input_blocked output_valid output_fire output_blocked output_empty output_refill_bubble queue_occupancy flush",
    "ftq": "cycles occupancy bpu_s1_fire bpu_s2_fire bpu_s1_blocked bpu_s1_blocked_full_only bpu_s1_blocked_redirect_only bpu_s1_blocked_full_and_redirect full_retire_s1_credit_opportunity bpu_s2_blocked bpu_alloc bpu_s2_update bpu_s2_override can_alloc full no_entry ifu_req_valid ifu_req_fire ifu_req_blocked bpu_bypass s2_bypass frontend_redirect backend_redirect ifu_correction redirect_blackout head_complete training_pending retire_candidate retire_block_redirect retire_block_incomplete retire_block_training_valid retire_block_update_pending retire",
    "dcache_load": "probe_accepts attempts classified tag_hits tag_misses mshr_forwarded_misses array_hit_and_mshr_forward array_replays mshr_requests mshr_accepted mshr_full_replays s0_blocked_cycles s1_held_cycles",
    "dcache_store": "lookup_attempts tag_hits tag_misses miss_accepted replay_results hit_responses s2_held_cycles",
    "dcache_memory": "acquire_requests acquire_blocked_cycles refill_lines response_beats response_blocked_cycles writeback_or_probe_requests",
    "rob_recovery": "exact_snapshot_redirects older_snapshot_redirects no_snapshot_redirects walk_redirects walk_starts walk_restarts walk_stopped_by_exact_snapshot walk_cycles walk_instructions walk_completes",
    "rename_snapshot": "skipped_lanes skipped_cycles capture_lanes",
    "rename_snapshot_freelist": "used_slots full_cycles captures retired redirect_uses_snapshot redirect_exact_snapshot redirect_no_snapshot",
    "rename_snapshot_map": "used_slots captures retired redirect_uses_snapshot redirect_exact_snapshot redirect_no_snapshot",
}
SCHEMA = {scope: set(names.split()) for scope, names in SCHEMA.items()}
OPTIONAL_COUNTERS = {
    (scope, name)
    for scope, names in SCHEMA.items()
    for name in names
    if scope in {"bpu_control", "bpu_resolution", "ifu", "icache", "ibuffer", "ftq", "rob_recovery", "rename_snapshot", "rename_snapshot_freelist", "rename_snapshot_map"}
    and not (scope == "bpu_control" and name == "prediction_port_stall_cycles")
}
ANSI = re.compile(r"\x1b\[[0-?]*[ -/]*[@-~]")
RECORD = re.compile(r"\[PERF_(BEGIN|WINDOW|EVENT|WARNING)\]([^\r\n]*)")
FIELDS = re.compile(r"([A-Za-z][A-Za-z0-9_]*)\s*=\s*([A-Za-z0-9_.]+)")


def clean_log(text):
    return re.sub(r"[\x00-\x08\x0b-\x1f\x7f]", "", ANSI.sub("", text))


def ratio(numerator, denominator, scale=1):
    return {"numerator": numerator, "denominator": denominator,
            "value": scale * numerator / denominator if denominator else None}


def validate_window(window):
    errors = window["errors"]
    counts = window["counts"]
    required = {"core", "bpu", "icache", "dcache_load0", "dcache_store", "dcache_memory"}
    for scope in sorted(required - counts.keys()):
        errors.append("missing scope " + scope)
    for scope, events in counts.items():
        schema = SCHEMA.get("dcache_load" if re.fullmatch(r"dcache_load\d+", scope) else scope)
        if schema is None:
            errors.append("unknown scope " + scope)
            continue
        for name in sorted(schema - events.keys()):
            if (scope, name) not in OPTIONAL_COUNTERS:
                errors.append("missing counter " + scope + "." + name)
        for name in sorted(events.keys() - schema):
            errors.append("unknown counter " + scope + "." + name)
    header = window["window"]
    if header is None:
        errors.append("missing PERF_WINDOW")
    else:
        if header["end"] - header["begin"] != header["cycles"]:
            errors.append("window end - begin differs from cycles")
        if window["begin"] != header["begin"]:
            errors.append("PERF_BEGIN absent or inconsistent with window begin")
        if header["complete"] not in (0, 1):
            errors.append("complete must be 0 or 1")
        if counts.get("core", {}).get("cycles") != header["cycles"]:
            errors.append("core.cycles differs from window cycles")
    # Do not calculate apparently plausible rates from missing or malformed inputs.
    if errors:
        window.update(valid=False, metrics={})
        return

    def check(ok, description):
        if not ok:
            errors.append(description)

    bpu, icache, core = (counts[s] for s in ("bpu", "icache", "core"))
    check(bpu["correct_predictions"] + bpu["total_mispredicts"] == bpu["cfi_resolved"], "BPU correct + mispredict != resolved")
    check(bpu["conditional_direction_correct"] <= bpu["conditional_resolved"] <= bpu["cfi_resolved"], "BPU conditional counts out of range")
    check(bpu["direction_mispredicts"] + bpu["target_mispredicts"] == bpu["total_mispredicts"], "BPU direction + target errors != total errors")
    check(icache["tag_hits"] + icache["tag_misses"] == icache["classified"], "ICache tag partition mismatch")
    check(icache["refill_bypass"] + icache["array_service"] + icache["miss_wait"] == icache["classified"], "ICache service partition mismatch")
    load_scopes = sorted(s for s in counts if re.fullmatch(r"dcache_load\d+", s))
    for scope in load_scopes:
        c = counts[scope]
        check(c["attempts"] == c["classified"] + c["array_replays"], scope + " attempt partition mismatch")
        check(c["tag_hits"] + c["tag_misses"] == c["classified"], scope + " tag partition mismatch")
        check(c["mshr_forwarded_misses"] <= c["tag_misses"], scope + " forwarding exceeds misses")
        check(c["mshr_accepted"] <= c["mshr_requests"], scope + " accepts exceed requests")
    store = counts["dcache_store"]
    check(store["tag_hits"] + store["tag_misses"] == store["lookup_attempts"], "DCache store partition mismatch")
    if "ifu" in counts:
        c = counts["ifu"]
        check(c["jal_correct_predictions"] + c["jal_missing_predictions"] + c["jal_wrong_targets"] == c["jal_instructions"], "IFU JAL prediction partition mismatch")
        check(c["jal_missing_predictions"] + c["jal_wrong_targets"] == c["jal_corrections"], "IFU JAL correction partition mismatch")
    if "bpu_commit" in counts:
        c = counts["bpu_commit"]
        known = c["conditional_with_snapshot"]
        check(known + c["conditional_without_snapshot"] == c["conditional_commits"], "BPU commit snapshot coverage partition mismatch")
        check(c["conditional_training_selected"] + c["conditional_training_omitted"] == c["conditional_commits"], "BPU conditional training partition mismatch")
        check(c["conditional_training_selected"] <= c["cfi_training_selected"] <= c["cfi_commits"], "BPU selected training counts out of range")
        check(c["conditional_commits"] <= c["cfi_commits"], "BPU committed conditional count out of range")
        check(c["raw_direction_correct"] <= known and c["s2_direction_correct"] <= known, "BPU committed accuracy counts out of range")
        check(c["raw_direction_correct"] - c["s2_direction_correct"] == c["raw_correct_s2_wrong"] - c["raw_wrong_s2_correct"], "BPU raw/S2 accuracy delta mismatch")
        losses = sum(c[k] for k in ("raw_correct_taken_btb_miss", "raw_correct_taken_type_miss", "raw_correct_taken_fetch_masked", "raw_correct_taken_not_selected", "other_adoption_losses"))
        check(losses == c["raw_correct_s2_wrong"], "BPU adoption loss partition mismatch")
        check(c["btb_misses"] + c["btb_type_misses"] <= known, "BPU BTB classification count out of range")
    if "ifu_branch" in counts:
        c = counts["ifu_branch"]
        check(c["conditional_correct_predictions"] + c["conditional_missing_predictions"] + c["conditional_wrong_targets"] == c["conditional_candidates"], "IFU conditional prediction partition mismatch")
        check(c["conditional_missing_predictions"] + c["conditional_wrong_targets"] == c["conditional_corrections"], "IFU conditional correction partition mismatch")
    if "ftq" in counts:
        c = counts["ftq"]
        s1_split = {"bpu_s1_blocked", "bpu_s1_blocked_full_only", "bpu_s1_blocked_redirect_only", "bpu_s1_blocked_full_and_redirect"}
        retire_split = {"retire_candidate", "retire_block_redirect", "retire_block_incomplete",
                        "retire_block_training_valid", "retire_block_update_pending", "retire"}
        if s1_split <= c.keys():
            check(c["bpu_s1_blocked"] == c["bpu_s1_blocked_full_only"] +
                  c["bpu_s1_blocked_redirect_only"] + c["bpu_s1_blocked_full_and_redirect"],
                  "FTQ BPU S1 blocked-reason partition mismatch")
        if retire_split <= c.keys():
            check(c["retire_candidate"] == c["retire_block_redirect"] + c["retire_block_incomplete"] +
                  c["retire_block_training_valid"] + c["retire_block_update_pending"] + c["retire"],
                  "FTQ retirement-reason partition mismatch")
        if {"full_retire_s1_credit_opportunity", "bpu_s1_blocked_full_only"} <= c.keys():
            check(c["full_retire_s1_credit_opportunity"] <= c["bpu_s1_blocked_full_only"],
                  "FTQ retirement-credit opportunity exceeds full-only S1 stalls")
    if "bpu_gshare" in counts:
        c = counts["bpu_gshare"]
        check(c["training_write_bypass_hits"] <= c["training_writes"], "GShare bypass hits exceed writes")
    if errors:
        window.update(valid=False, metrics={})
        return
    metrics = {
        "ipc": ratio(core["retired_instructions"], core["cycles"]),
        "conditional_direction_accuracy": ratio(bpu["conditional_direction_correct"], bpu["conditional_resolved"]),
        "cfi_prediction_accuracy": ratio(bpu["correct_predictions"], bpu["cfi_resolved"]),
        "wb_mispredict_mpki": ratio(bpu["total_mispredicts"], core["retired_instructions"], 1000),
        "icache_tag_query_hit_rate": ratio(icache["tag_hits"], icache["classified"]),
        "dcache_load_tag_query_hit_rate": ratio(sum(counts[s]["tag_hits"] for s in load_scopes), sum(counts[s]["classified"] for s in load_scopes)),
        "dcache_store_tag_query_hit_rate": ratio(store["tag_hits"], store["lookup_attempts"]),
    }
    window["prediction_stage"] = ("BRU resolution/writeback after IFU direct-CFI repair" if "ifu_branch" in counts else
                                  "BRU resolution/writeback after IFU direct-JAL repair" if "ifu" in counts else
                                  "BRU resolution/writeback")
    if "ifu_branch" in counts:
        c = counts["ifu_branch"]
        metrics["ifu_conditional_correction_rate"] = ratio(c["conditional_corrections"], c["conditional_candidates"])
    if "ifu" in counts:
        c = counts["ifu"]
        metrics["ifu_jal_initial_prediction_accuracy"] = ratio(c["jal_correct_predictions"], c["jal_instructions"])
        metrics["ifu_jal_repair_rate"] = ratio(c["jal_corrections"], c["jal_instructions"])
    if "bpu_control" in counts:
        metrics["prediction_port_stall_fraction"] = ratio(
            counts["bpu_control"]["prediction_port_stall_cycles"], core["cycles"]
        )
    if "bpu_commit" in counts:
        c = counts["bpu_commit"]
        metrics["committed_gshare_raw_direction_accuracy"] = ratio(c["raw_direction_correct"], c["conditional_with_snapshot"])
        metrics["committed_s2_direction_accuracy"] = ratio(c["s2_direction_correct"], c["conditional_with_snapshot"])
        metrics["committed_gshare_snapshot_coverage_rate"] = ratio(c["conditional_with_snapshot"], c["conditional_commits"])
        metrics["conditional_training_selection_rate"] = ratio(c["conditional_training_selected"], c["conditional_commits"])
        metrics["committed_conditional_btb_hit_rate"] = ratio(c["conditional_with_snapshot"] - c["btb_misses"], c["conditional_with_snapshot"])
    for scope, events in counts.items():
        for name, value in events.items():
            if name.endswith("_cycles"):
                metrics[scope + "." + name + "_fraction"] = ratio(value, core["cycles"])
    fraction_events = {
        "input_blocked", "output_empty", "output_blocked", "output_refill_bubble",
        "f0_stall", "f1_stall", "f2_stall", "f0_flush", "f1_flush", "f2_flush", "f3_flush",
        "redirect_flush", "req_blocked", "resp_blocked", "s1_held", "s2_wait_slot", "s2_wait_fill",
        "s0_blocked", "s1_blocked", "s2_blocked", "redirect_blackout", "bpu_s1_blocked",
        "bpu_s2_blocked", "bpu_s1_fire", "bpu_s2_fire", "bpu_alloc", "bpu_s1_blocked_full_only",
        "bpu_s1_blocked_redirect_only", "bpu_s1_blocked_full_and_redirect",
        "full_retire_s1_credit_opportunity", "full", "no_entry",
        "ifu_req_blocked", "frontend_redirect", "backend_redirect", "ifu_correction",
        "training_pending", "head_complete", "retire_candidate", "retire_block_redirect",
        "retire_block_incomplete", "retire_block_training_valid", "retire_block_update_pending", "retire"
    }
    for scope, events in counts.items():
        for name in fraction_events.intersection(events):
            metrics[scope + "." + name + "_fraction"] = ratio(events[name], core["cycles"])
    if "ibuffer" in counts:
        metrics["ibuffer.queue_occupancy_average"] = ratio(
            counts["ibuffer"]["queue_occupancy"], counts["ibuffer"]["cycles"]
        )
    if "ftq" in counts:
        metrics["ftq.occupancy_average"] = ratio(
            counts["ftq"]["occupancy"], counts["ftq"]["cycles"]
        )
        if "full_retire_s1_credit_opportunity" in counts["ftq"]:
            metrics["ftq.full_retire_credit_opportunities_per_s1_stall"] = ratio(
                counts["ftq"]["full_retire_s1_credit_opportunity"], counts["ftq"]["bpu_s1_blocked"]
            )
        if "bpu_training" in counts:
            metrics["ftq.training_pending_cycles_per_update"] = ratio(
                counts["ftq"]["training_pending"], counts["bpu_training"]["updates_sent"]
            )
    if "rob_recovery" in counts:
        c = counts["rob_recovery"]
        metrics["rob_recovery.snapshot_use_rate"] = ratio(
            c["exact_snapshot_redirects"] + c["older_snapshot_redirects"],
            c["exact_snapshot_redirects"] + c["older_snapshot_redirects"] + c["no_snapshot_redirects"]
        )
        metrics["rob_recovery.walk_cycles_fraction"] = ratio(c["walk_cycles"], core["cycles"])
    if "rename_snapshot" in counts:
        c = counts["rename_snapshot"]
        metrics["rename_snapshot.skipped_cycle_fraction"] = ratio(c["skipped_cycles"], core["cycles"])
    if "rename_snapshot_freelist" in counts:
        c = counts["rename_snapshot_freelist"]
        metrics["rename_snapshot.full_cycle_fraction"] = ratio(c["full_cycles"], core["cycles"])
        metrics["rename_snapshot.average_live_slots"] = ratio(c["used_slots"], core["cycles"])
    window.update(valid=not errors and header["complete"] == 1, metrics=metrics)


def analyze(text, coremark_iterations=None, run_metadata=None):
    text = clean_log(text)
    windows, errors, warnings = {}, [], []
    for match in RECORD.finditer(text):
        kind, payload = match.groups()
        pairs = FIELDS.findall(payload)
        fields = dict(pairs)
        if len(pairs) != len(fields):
            errors.append("duplicate field in PERF_" + kind)
            continue
        if not fields.get("id", "").isdigit():
            errors.append("missing or invalid window ID in PERF_" + kind)
            continue
        index = int(fields["id"])
        if kind == "WARNING":
            warnings.append(payload.strip())
            continue
        window = windows.setdefault(index, {"id": index, "begin": None, "window": None, "counts": {}, "errors": []})
        expected = {"BEGIN": {"id", "cycle"}, "WINDOW": {"id", "begin", "end", "cycles", "complete"}, "EVENT": {"id", "scope", "name", "value"}}[kind]
        if set(fields) != expected:
            window["errors"].append("missing/unknown fields in PERF_" + kind)
            continue
        numeric = expected - {"name", "scope"}
        if any(not fields[key].isdigit() or int(fields[key]) >= 2 ** 64 for key in numeric):
            window["errors"].append("invalid unsigned numeric field in PERF_" + kind)
            continue
        if kind == "BEGIN":
            if window["begin"] is not None:
                window["errors"].append("duplicate PERF_BEGIN")
            window["begin"] = int(fields["cycle"])
        elif kind == "WINDOW":
            if window["window"] is not None:
                window["errors"].append("duplicate PERF_WINDOW")
            window["window"] = {key: int(fields[key]) for key in expected - {"id"}}
        else:
            scope, name = fields["scope"], fields["name"]
            events = window["counts"].setdefault(scope, {})
            if name in events:
                window["errors"].append("duplicate counter " + scope + "." + name)
            events[name] = int(fields["value"])
    for window in windows.values():
        validate_window(window)
    if not windows:
        errors.append("no performance windows found")
    disabled = "difftest is not enabled" in text.lower()
    functional = {
        "good_trap": "HIT GOOD TRAP" in text,
        "diff_active": "Difftest enabled" in text and "The reference model is " in text and not disabled,
        "failure_detected": bool(re.search(r"HIT BAD TRAP|Core\s+\d+: FAILED|Assertion failed|Assertion.*failed|U280_PERF_EXIT code=[1-9]", text)),
    }
    functional["passed"] = functional["good_trap"] and functional["diff_active"] and not functional["failure_detected"]
    if coremark_iterations is not None:
        expected = {"seedcrc": "e9f5", "crclist": "e714", "crcmatrix": "1fd7", "crcstate": "8e3a"}
        if coremark_iterations in (1, 10):
            expected["crcfinal"] = {1: "e714", 10: "fcaf"}[coremark_iterations]
        actual = {}
        for name, crc in expected.items():
            found = re.findall(r"\b" + name + r"\s*:\s*(?:0x)?([0-9a-fA-F]+)", text)
            actual[name] = found[-1].lower().zfill(4) if found else None
        iteration_matches = re.findall(r"\bIterations\s*:\s*(\d+)", text)
        minimum_duration_warning = "Must execute for at least 10 secs" in text
        # The standard short-run duration warning is permitted, CRC failures are not.
        coremark = {"iterations": coremark_iterations, "crcs": actual, "expected_crcs": expected,
                    "crc_passed": actual == expected,
                    "iterations_match": bool(iteration_matches and int(iteration_matches[-1]) == coremark_iterations),
                    "minimum_duration_warning": minimum_duration_warning,
                    "official_score": False,
                    "exit_zero": "U280_PERF_EXIT code=0" in text}
        for label, key in (("Total ticks", "timed_cycles"), ("U280 timed instructions", "timed_instructions")):
            found = re.findall(re.escape(label) + r"\s*:\s*(\d+)", text)
            coremark[key] = int(found[-1]) if found else None
        functional["coremark"] = coremark
        functional["passed"] &= coremark["crc_passed"] and coremark["iterations_match"] and coremark["exit_zero"]
    if run_metadata is not None and (run_metadata.get("status") != "exited" or run_metadata.get("returncode") != 0):
        errors.append("simulator did not finish with exit status zero")
    return {"schema_version": 1, "errors": errors, "warnings": warnings,
            "functional": functional, "windows": [windows[i] for i in sorted(windows)],
            "valid": not errors and functional["passed"] and bool(windows) and all(w["valid"] for w in windows.values())}


def render(report):
    lines = ["Functional + complete counter validation: " + ("PASS" if report["valid"] else "FAIL")]
    for window in report["windows"]:
        lines.append("Window %d: %s" % (window["id"], "valid" if window["valid"] else "incomplete/invalid"))
        if "prediction_stage" in window:
            lines.append("  Prediction metric stage: " + window["prediction_stage"])
        for name, entry in window["metrics"].items():
            if name.endswith("_fraction") and name != "prediction_port_stall_fraction":
                continue
            value = entry["value"]
            display = "unavailable" if value is None else ("%.3f%%" % (100 * value) if name.endswith(("accuracy", "rate", "fraction")) else "%.5f" % value)
            lines.append("  %s: %s (%d/%d)" % (name, display, entry["numerator"], entry["denominator"]))
        lines.extend("  ERROR: " + e for e in window["errors"])
    lines.extend("ERROR: " + e for e in report["errors"])
    return "\n".join(lines) + "\n"


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("log", type=Path)
    ap.add_argument("--counter-log", type=Path, help="Separate Chisel stderr counter stream")
    ap.add_argument("--run-metadata", type=Path, help="run_vcs.py status/exit metadata")
    ap.add_argument("--json", type=Path)
    ap.add_argument("--coremark-iterations", type=int)
    args = ap.parse_args()
    text = args.log.read_text(errors="replace")
    if args.counter_log:
        text += "\n" + args.counter_log.read_text(errors="replace")
    metadata = json.loads(args.run_metadata.read_text()) if args.run_metadata else None
    report = analyze(text, args.coremark_iterations, metadata)
    report["source_log"] = str(args.log.resolve())
    if args.json:
        args.json.write_text(json.dumps(report, indent=2) + "\n")
    print(render(report), end="")
    return 0 if report["valid"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
