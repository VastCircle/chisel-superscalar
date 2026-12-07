import unittest

from analyze_vcs_counters import SCHEMA, analyze


def sample(complete=1):
    counts = {scope: dict.fromkeys(names, 0) for scope, names in SCHEMA.items()}
    counts["dcache_load0"] = counts.pop("dcache_load")
    counts["core"].update(cycles=100, retired_instructions=50)
    counts["bpu"].update(cfi_resolved=10, conditional_resolved=8, conditional_direction_correct=6,
                         correct_predictions=7, total_mispredicts=3, direction_mispredicts=2, target_mispredicts=1)
    counts["icache"].update(classified=10, tag_hits=8, tag_misses=2, array_service=8, miss_wait=2)
    lines = ["\x02[PERF_BEGIN] id= 1 cycle= 100"]
    lines += ["[PERF_EVENT] id= 1 scope=%s name=%s value= %d" % (scope, name, value)
              for scope, events in counts.items() for name, value in sorted(events.items())]
    lines += ["[PERF_WINDOW] id= 1 begin= 100 end= 200 cycles= 100 complete= %d" % complete,
              "The reference model is nemu.so", "Difftest enabled.", "HIT GOOD TRAP"]
    return "\n".join(lines)


class CounterReportTest(unittest.TestCase):
    def test_optional_btb_update_scope_checks_serial_port_occupancy(self):
        old_log = "\n".join(line for line in sample().splitlines() if "scope=l1btb_update " not in line)
        self.assertTrue(analyze(old_log)["valid"])
        log = sample()
        for name, value in (("read_cycles", 30), ("write_cycles", 25),
                            ("metadata_write_cycles", 25), ("completed", 30),
                            ("current_hits", 25), ("allocations", 4),
                            ("queue_occupancy_sum", 400)):
            log = log.replace(f"scope=l1btb_update name={name} value= 0",
                              f"scope=l1btb_update name={name} value= {value}")
        self.assertTrue(analyze(log)["valid"])
        self.assertFalse(analyze(log.replace("name=write_cycles value= 25",
                                             "name=write_cycles value= 80"))["valid"])
        self.assertFalse(analyze(log.replace("name=queue_occupancy_sum value= 400",
                                             "name=queue_occupancy_sum value= 801"))["valid"])

    def test_btb_unchanged_skips_and_independent_write_enables(self):
        log = sample()
        for name, value in (("read_cycles", 30), ("write_cycles", 5),
                            ("metadata_write_cycles", 3), ("target_write_cycles", 4),
                            ("completed", 30), ("unchanged_skips", 25)):
            log = log.replace(f"scope=l1btb_update name={name} value= 0",
                              f"scope=l1btb_update name={name} value= {value}")
        self.assertTrue(analyze(log)["valid"])
        self.assertFalse(analyze(log.replace("name=unchanged_skips value= 25",
                                             "name=unchanged_skips value= 26"))["valid"])
        self.assertFalse(analyze(log.replace("name=target_write_cycles value= 4",
                                             "name=target_write_cycles value= 6"))["valid"])
        # Prior RMW logs have the scope but predate the dirty-write counters.
        legacy = "\n".join(line for line in log.splitlines()
                           if not ("scope=l1btb_update " in line and any(
                               f"name={name} " in line for name in (
                                   "metadata_write_cycles", "target_write_cycles", "unchanged_skips"))))
        self.assertTrue(analyze(legacy)["valid"])

    def test_optional_committed_gshare_counters_validate_partitions(self):
        text = sample()
        values = dict(cfi_commits=10, conditional_commits=8, conditional_with_snapshot=7,
                      conditional_without_snapshot=1, raw_direction_correct=6,
                      s2_direction_correct=4, raw_correct_s2_wrong=3, raw_wrong_s2_correct=1,
                      raw_correct_taken_btb_miss=2, raw_correct_taken_fetch_masked=1,
                      raw_correct_taken_fetch_masked_other=1,
                      raw_correct_taken_fetch_masked_slot_0=1,
                      cfi_training_selected=8, conditional_training_selected=6,
                      conditional_training_omitted=2)
        for name, value in values.items():
            text = text.replace(f"scope=bpu_commit name={name} value= 0", f"scope=bpu_commit name={name} value= {value}")
        report = analyze(text)
        self.assertTrue(report["valid"], report)
        metrics = report["windows"][0]["metrics"]
        self.assertEqual(metrics["committed_gshare_raw_direction_accuracy"]["value"], 6/7)
        self.assertEqual(metrics["conditional_training_selection_rate"]["value"], 6/8)
        self.assertFalse(analyze(text.replace("name=raw_correct_taken_btb_miss value= 2", "name=raw_correct_taken_btb_miss value= 1"))["valid"])

    def test_optional_ifu_counters_preserve_older_log_compatibility(self):
        log = "\n".join(line for line in sample().splitlines() if "scope=ifu " not in line and "scope=ifu_branch " not in line)
        self.assertTrue(analyze(log)["valid"])
        self.assertEqual(analyze(log)["windows"][0]["prediction_stage"], "BRU resolution/writeback")

    def test_ifu_conditional_repairs_validate_their_own_partition(self):
        log = sample()
        for name, value in (("conditional_candidates", 4), ("conditional_corrections", 2),
                            ("conditional_missing_predictions", 1), ("conditional_wrong_targets", 1),
                            ("conditional_correct_predictions", 2)):
            log = log.replace(f"scope=ifu_branch name={name} value= 0", f"scope=ifu_branch name={name} value= {value}")
        report = analyze(log)
        self.assertTrue(report["valid"], report)
        self.assertEqual(report["windows"][0]["metrics"]["ifu_conditional_correction_rate"]["value"], .5)
        self.assertFalse(analyze(log.replace("name=conditional_corrections value= 2", "name=conditional_corrections value= 1"))["valid"])

    def test_ifu_repairs_are_separate_from_backend_prediction_metrics(self):
        log = sample()
        for name, value in (("jal_instructions", 3), ("jal_corrections", 1),
                            ("jal_missing_predictions", 1), ("jal_correct_predictions", 2)):
            log = log.replace("scope=ifu name=%s value= 0" % name, "scope=ifu name=%s value= %d" % (name, value))
        report = analyze(log)
        self.assertTrue(report["valid"], report)
        self.assertAlmostEqual(report["windows"][0]["metrics"]["ifu_jal_initial_prediction_accuracy"]["value"], 2/3)
        self.assertFalse(analyze(log.replace("scope=ifu name=jal_corrections value= 1", "scope=ifu name=jal_corrections value= 2"))["valid"])

    def test_optional_prediction_port_stall_scope(self):
        log = sample().replace("[PERF_EVENT] id= 1 scope=bpu_control name=prediction_port_stall_cycles value= 0\n", "")
        log += "\n[PERF_EVENT] id= 1 scope=bpu_control name=prediction_port_stall_cycles value= 7"
        self.assertTrue(analyze(log)["valid"])
        self.assertEqual(analyze(log)["windows"][0]["counts"]["bpu_control"]["prediction_port_stall_cycles"], 7)
        self.assertEqual(analyze(log)["windows"][0]["metrics"]["prediction_port_stall_fraction"]["value"], .07)

    def test_ftq_pressure_and_training_metrics(self):
        log = sample()
        for scope, name, value in (("ftq", "head_complete", 60), ("ftq", "retire", 30),
                                   ("ftq", "training_pending", 20), ("ftq", "retire_candidate", 50),
                                   ("ftq", "retire_block_update_pending", 20),
                                   ("bpu_training", "updates_sent", 10)):
            old = f"scope={scope} name={name} value= 0"
            new = f"scope={scope} name={name} value= {value}"
            log = log.replace(old, new)
        report = analyze(log)
        self.assertTrue(report["valid"], report)
        metrics = report["windows"][0]["metrics"]
        self.assertEqual(metrics["ftq.head_complete_fraction"]["value"], .6)
        self.assertEqual(metrics["ftq.retire_fraction"]["value"], .3)
        self.assertEqual(metrics["ftq.training_pending_cycles_per_update"]["value"], 2)

    def test_ftq_block_reason_partitions_and_same_cycle_credit_metric(self):
        log = sample()
        values = {
            "bpu_s1_blocked": 3,
            "bpu_s1_blocked_full_only": 1,
            "bpu_s1_blocked_redirect_only": 1,
            "bpu_s1_blocked_full_and_redirect": 1,
            "full_retire_s1_credit_opportunity": 1,
            "retire_candidate": 10,
            "retire_block_redirect": 1,
            "retire_block_incomplete": 3,
            "retire_block_incomplete_unknown": 1,
            "retire_block_incomplete_waiting": 2,
            "retire_block_training_valid": 2,
            "retire_block_update_pending": 2,
            "retire": 2,
        }
        for name, value in values.items():
            old = f"scope=ftq name={name} value= 0"
            new = f"scope=ftq name={name} value= {value}"
            log = log.replace(old, new)
        report = analyze(log)
        self.assertTrue(report["valid"], report)
        self.assertEqual(
            report["windows"][0]["metrics"]["ftq.full_retire_credit_opportunities_per_s1_stall"]["value"],
            1/3,
        )
        self.assertFalse(analyze(log.replace(
            "scope=ftq name=bpu_s1_blocked_full_and_redirect value= 1",
            "scope=ftq name=bpu_s1_blocked_full_and_redirect value= 0",
        ))["valid"])
        self.assertFalse(analyze(log.replace(
            "scope=ftq name=retire_block_update_pending value= 2",
            "scope=ftq name=retire_block_update_pending value= 1",
        ))["valid"])

    def test_new_ftq_reason_counters_are_optional_for_older_logs(self):
        names = (
            "bpu_s1_blocked_full_only", "bpu_s1_blocked_redirect_only",
            "bpu_s1_blocked_full_and_redirect", "full_retire_s1_credit_opportunity",
            "retire_candidate", "retire_block_redirect", "retire_block_incomplete",
            "retire_block_incomplete_unknown", "retire_block_incomplete_waiting",
            "retire_block_training_valid", "retire_block_update_pending",
        )
        log = sample()
        for name in names:
            log = "\n".join(line for line in log.splitlines() if f"scope=ftq name={name} " not in line)
        self.assertTrue(analyze(log)["valid"])

    def test_padded_and_out_of_order_window(self):
        report = analyze(sample())
        self.assertTrue(report["valid"], report)
        metrics = report["windows"][0]["metrics"]
        self.assertEqual(metrics["ipc"]["value"], .5)
        self.assertEqual(metrics["conditional_direction_accuracy"]["value"], .75)
        self.assertEqual(metrics["wb_mispredict_mpki"]["value"], 60)
        self.assertIsNone(metrics["dcache_load_tag_query_hit_rate"]["value"])

    def test_missing_or_duplicate_counter(self):
        line = "[PERF_EVENT] id= 1 scope=core name=cycles value= 100"
        for log in (sample().replace(line, ""), sample() + "\n" + line):
            self.assertFalse(analyze(log)["valid"])

    def test_missing_or_duplicate_fields(self):
        for new in ("scope=core", "id=1 id=1 scope=core", "id=1 scope=core extra=1"):
            self.assertFalse(analyze(sample().replace("id= 1 scope=core", new, 1))["valid"])

    def test_partition_rejects_plausible_but_wrong_rates(self):
        log = sample().replace("scope=icache name=tag_hits value= 8", "scope=icache name=tag_hits value= 9")
        self.assertFalse(analyze(log)["valid"])
        self.assertIn("ICache tag partition mismatch", analyze(log)["windows"][0]["errors"])

    def test_partial_windows_keep_counts_but_do_not_pass(self):
        report = analyze(sample(complete=0))
        self.assertFalse(report["valid"])
        self.assertEqual(report["windows"][0]["counts"]["core"]["cycles"], 100)

    def test_no_dump_or_good_trap_is_not_success(self):
        for log in (sample().replace("HIT GOOD TRAP", "HIT BAD TRAP"),
                    sample().replace("[PERF_WINDOW]", "[MISSING_WINDOW]"),
                    sample().replace("Difftest enabled.", "difftest is not enabled.")):
            self.assertFalse(analyze(log)["valid"])

    def test_cycle_span_and_unsigned_values(self):
        for old, new in (("end= 200", "end= 201"), ("value= 100", "value= -1")):
            self.assertFalse(analyze(sample().replace(old, new))["valid"])

    def test_success_text_cannot_override_timeout_status(self):
        for metadata in ({"status": "timeout", "returncode": 0}, {"status": "exited", "returncode": 1}):
            self.assertFalse(analyze(sample(), run_metadata=metadata)["valid"])
        self.assertTrue(analyze(sample(), run_metadata={"status": "exited", "returncode": 0})["valid"])

    def test_coremark_crc_and_short_run_warning(self):
        log = sample() + "\nIterations : 1\nseedcrc : 0xe9f5\n[0]crclist : 0xe714\n[0]crcmatrix : 0x1fd7\n[0]crcstate : 0x8e3a\n[0]crcfinal : 0xe714\nERROR! Must execute for at least 10 secs for a valid result!\nU280_PERF_EXIT code=0\n"
        self.assertTrue(analyze(log, 1)["valid"])
        self.assertFalse(analyze(log.replace("crcstate : 0x8e3a", "crcstate : 0x0000"), 1)["valid"])
        self.assertFalse(analyze(log, 10)["valid"])

    def test_optional_store_forward_reason_partitions(self):
        log = sample()
        extra = {
            ("lsu_forward", "store_forward_blocked"): 4,
            ("lsu_forward", "store_queue_blocked"): 1,
            ("lsu_forward", "sbuffer_blocked"): 3,
            ("lsu_forward", "both_blocked"): 0,
            ("sbuffer_forward", "blocked"): 3,
            ("sbuffer_forward", "lookup_invalid"): 1,
            ("sbuffer_forward", "cam_changed"): 1,
            ("sbuffer_forward", "lookup_start"): 1,
        }
        for (scope, name), value in extra.items():
            log = log.replace(f"scope={scope} name={name} value= 0",
                              f"scope={scope} name={name} value= {value}")
        report = analyze(log)
        self.assertTrue(report["valid"], report)
        self.assertEqual(report["windows"][0]["metrics"]["sbuffer_forward.lookup_start_fraction"]["value"], .01)
        bad = log.replace("scope=sbuffer_forward name=other value= 0", "scope=sbuffer_forward name=other value= 1")
        self.assertFalse(analyze(bad)["valid"])


if __name__ == "__main__":
    unittest.main()
