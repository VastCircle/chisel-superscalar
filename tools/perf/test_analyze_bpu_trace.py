import unittest

from analyze_bpu_trace import TraceAnalyzer, committed_counts, instruction_sizes, software_models, update_row


SCHEMA = dict(banks=4, pht_rows=1024, fetch_bytes=8, ftq_entries=16, meta_index_shift=8)


def event(source, kind, time, **fields):
    return dict(source=source, kind=kind, time=time, **fields)


def one_branch_trace(bad_meta=False):
    pc = 0x80000000
    return [
        [event("bpu", "BEGIN", 0, id=0)],
        [event("bpu", "Q", 1, ftq=0, pc=pc), event("gshare", "Q", 1, pc=pc, ghr=0, index=0)],
        [event("bpu", "A", 2, ftq=0, pc=pc, ghr=0)],
        [event("bpu", "P", 3, ftq=0, pc=pc, ghr=0, mask=7, raw_valid=15,
               raw_taken=0, btb_hits=1, btb_branches=1, taken=0, slot=0,
               meta=256 if bad_meta else 0, composed_meta=0)],
        [event("bruunit", "R", 4, pc=pc, inst=0x63, ftq=0, rob=0, taken=1, predicted=0)],
        [event("rob", "C", 5, lane=0, pc=pc, inst=0x63, ftq=0, rob=0, slot=0, type=1, taken=1)],
        [event("bpu", "U", 6, pc=pc, slot=0, conditional=1, taken=1, composed_meta=0)],
        [event("gshare", "W", 7, index=0, slot=0, taken=1, meta=256 if bad_meta else 0, base=0, data=1, bypass=0)],
        [event("bpu", "END", 8, id=1)],
    ]


def replay(groups):
    a = TraceAnalyzer(SCHEMA)
    for group in groups:
        a.cycle(group[0]["time"], group)
    return a


class BpuTraceAnalysisTest(unittest.TestCase):
    def test_instruction_length_comes_from_elf_not_expanded_uop(self):
        sizes = instruction_sizes("    80000466:\tffe5\tbnez a5,8000045e\n    80000706:\td0bff0ef\tjal ra,80000410\n")
        self.assertEqual(sizes, {0x80000466: 2, 0x80000706: 4})

    def test_one_branch_links_query_snapshot_resolution_commit_and_training(self):
        a = replay(one_branch_trace())
        c = dict.fromkeys(__import__("analyze_vcs_counters").SCHEMA["bpu_commit"], 0)
        c.update(cfi_commits=1, conditional_commits=1, conditional_with_snapshot=1,
                 taken_conditional_commits=1, cfi_training_selected=1, conditional_training_selected=1)
        native = dict(valid=True, windows=[dict(id=1, counts=dict(bpu_commit=c))])
        report = a.finish(native)
        self.assertTrue(report["valid"], report["errors"])
        self.assertEqual(report["windows"][0]["metrics"]["raw_gshare_accuracy"]["value"], 0)
        self.assertEqual(a.memory[0], 1)
        self.assertEqual(len(a.selected) + len(a.training), 0)

    def test_counter_or_meta_mismatch_cannot_produce_valid_results(self):
        a = replay(one_branch_trace(bad_meta=True))
        self.assertTrue(any("response index" in e["description"] for e in a.errors))
        a = replay(one_branch_trace())
        report = a.finish(dict(valid=True, windows=[dict(id=1, counts=dict(bpu_commit={}))]))
        self.assertFalse(report["valid"])
        self.assertTrue(any("native/trace counter" in e["description"] for e in report["errors"]))

    def test_reused_ftq_metadata_is_a_dut_finding_with_native_coverage_loss(self):
        groups = one_branch_trace()[:5]
        pc = 0x80000000
        groups += [
            [event("bpu", "Q", 5, ftq=16, pc=pc+8), event("gshare", "Q", 5, pc=pc+8, ghr=0, index=1)],
            [event("bpu", "A", 6, ftq=16, pc=pc+8, ghr=0)],
            [event("bpu", "P", 7, ftq=16, pc=pc+8, ghr=0, mask=7, raw_valid=15,
                   raw_taken=0, btb_hits=0, btb_branches=0, taken=0, slot=0,
                   meta=256, composed_meta=256 << 16)],
            [event("rob", "C", 8, lane=0, pc=pc, inst=0x63, ftq=0, rob=0, slot=0, type=1, taken=1)],
            [event("bpu", "U", 9, pc=pc, slot=0, conditional=1, taken=1, composed_meta=256 << 16)],
            [event("gshare", "W", 10, index=1, slot=0, taken=1, meta=256, base=0, data=1, bypass=0)],
            [event("bpu", "END", 11, id=1)],
        ]
        a = replay(groups)
        self.assertFalse(a.errors, a.errors)
        self.assertTrue(a.commits[0]["known"])
        self.assertFalse(a.commits[0]["native_known"])
        self.assertEqual(committed_counts(a.commits)["conditional_without_snapshot"], 1)
        self.assertEqual(a.contracts["ftq_generation_reused_before_cfi_commit"], 1)
        self.assertEqual(a.contracts["ftq_training_meta_replaced"], 1)
        self.assertEqual(a.contracts["gshare_training_meta_replaced"], 1)

    def test_saturation_preserves_every_other_counter(self):
        for row in range(256):
            for slot in range(4):
                for taken in (0, 1):
                    updated = update_row(row, slot, taken)
                    for bank in range(4):
                        value = (row >> (2*bank)) & 3
                        expected = min(3, value+1) if taken else max(0, value-1)
                        self.assertEqual((updated >> (2*bank)) & 3, expected if slot == bank else value)

    def test_actual_row_tracking_exposes_snapshot_overwrite_of_another_bank(self):
        groups = one_branch_trace()
        a = replay(groups[:-1])
        a.memory[0] = 13  # bank 0 = 1, bank 1 = 3, newer than saved base.
        a.training.append(a.commits[0])
        a.cycle(8, [event("gshare", "W", 8, index=0, slot=0, taken=1, meta=0, base=1, data=2, bypass=0)])
        self.assertEqual(a.stats["writes_clobbering_other_banks"], 1)
        self.assertEqual(a.stats["other_bank_counters_clobbered"], 1)

    def test_first_committed_jump_takes_the_single_training_slot(self):
        a = TraceAnalyzer(SCHEMA)
        a.cycle(1, [event("bruunit", "R", 1, rob=0, ftq=0, pc=0x80000000, taken=1, predicted=1),
                    event("bruunit", "R", 1, rob=1, ftq=1, pc=0x80000008, taken=0, predicted=0)])
        a.cycle(2, [event("rob", "C", 2, lane=0, rob=0, ftq=0, pc=0x80000000, slot=0, type=2, taken=1),
                    event("rob", "C", 2, lane=1, rob=1, ftq=1, pc=0x80000008, slot=0, type=1, taken=0)])
        counts = committed_counts(a.commits, multi_cycles=1)
        self.assertEqual(counts["cfi_training_selected"], 1)
        self.assertEqual(counts["conditional_training_selected"], 0)
        self.assertEqual(counts["conditional_training_omitted"], 1)
        self.assertEqual(counts["conditional_without_snapshot"], 1)

    def test_retained_mode_keeps_both_same_cycle_cfis_and_checks_scalar_drain_order(self):
        a = TraceAnalyzer(dict(SCHEMA, training_mode="retained_cfi"))
        a.cycle(1, [event("bruunit", "R", 1, rob=0, ftq=0, pc=0x80000000, taken=0, predicted=0),
                    event("bruunit", "R", 1, rob=1, ftq=0, pc=0x80000004, taken=1, predicted=1)])
        a.cycle(2, [event("rob", "C", 2, lane=0, rob=0, ftq=0, pc=0x80000000, slot=0, type=1, taken=0),
                    event("rob", "C", 2, lane=1, rob=1, ftq=0, pc=0x80000004, slot=2, type=1, taken=1)])
        counts = committed_counts(a.commits, multi_cycles=1)
        self.assertEqual(counts["conditional_training_selected"], 2)
        self.assertEqual(counts["conditional_training_omitted"], 0)
        for time, slot, taken in ((4, 0, 0), (5, 2, 1)):
            a.cycle(time, [event("bpu", "U", time, pc=0x80000000, slot=slot, taken=taken, conditional=1, composed_meta=0)])
        self.assertFalse(a.errors, a.errors)
        self.assertEqual(len(a.selected), 0)
        self.assertEqual(len(a.training), 2)

    def test_software_reference_warms_saturating_counters_and_distinguishes_history(self):
        records = [dict(pc=0x80000000, type=1, taken=1, slot=0, selected=True,
                        generation=i, known=False, window_id=1) for i in range(20)]
        models = software_models(records, SCHEMA)
        self.assertEqual(models["bimodal_1024x4"]["window_1"]["value"], 18/20)
        self.assertEqual(models["gshare_1024x4_branch_history"]["window_1"]["value"], 8/20)
        self.assertEqual(models["actual_index_serial_all_training"], {})
        # A software model and incomplete observations alone cannot certify RTL.
        a = replay(one_branch_trace())
        self.assertFalse(a.finish(partial=True)["valid"])


if __name__ == "__main__":
    unittest.main()
