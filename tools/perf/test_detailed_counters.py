import unittest

from analyze_vcs_counters import analyze
from detailed_counters import LATENCIES, REASONS, schema
from test_analyze_vcs_counters import sample


def append_scope(log, scope, counts):
    return log + '\n' + '\n'.join('[PERF_EVENT] id= 1 scope=%s name=%s value= %d' %
                                  (scope, name, value) for name, value in counts.items())


class DetailedCounterTest(unittest.TestCase):
    def test_three_width_rename_slots_use_slots_not_cpu_cycles(self):
        counts = dict(cycles=100, total_slots=300, offered_slots=200, blocked_slots=150,
                      raw_no_preg_slots=20, raw_dispatch_blocked_slots=130)
        counts.update({'reason_' + r + '_slots': 0 for r in REASONS})
        counts.update(reason_accepted_slots=50, reason_empty_slots=100,
                      reason_no_preg_slots=20, reason_older_lane_slots=130)
        log = append_scope(sample(), 'rename_dispatch', counts)
        result = analyze(log)
        self.assertTrue(result['valid'], result)
        self.assertAlmostEqual(result['windows'][0]['metrics']['rename_dispatch.accepted_slot_fraction']['value'], 1/6)
        self.assertFalse(analyze(log.replace('reason_empty_slots value= 100', 'reason_empty_slots value= 99'))['valid'])

    def test_multi_lane_histogram_partition_and_unbounded_bin(self):
        counts = dict(samples=4, sum=1009, max=1000, sum_overflow=0,
                      bin_0_1=1, bin_1_2=1, bin_2_4=0, bin_4_8=0, bin_8_inf=2)
        log = append_scope(sample(), 'hist_load_attempt_s0_writeback', counts)
        result = analyze(log)
        self.assertTrue(result['valid'], result)
        self.assertEqual(result['windows'][0]['metrics']['hist_load_attempt_s0_writeback.mean']['value'], 1009/4)
        for old, new in [('samples value= 4', 'samples value= 3'),
                         ('bin_4_8', 'bin_5_8'), ('sum_overflow value= 0', 'sum_overflow value= 1'),
                         ('sum value= 1009', 'sum value= 10000')]:
            with self.subTest(old=old):
                self.assertFalse(analyze(log.replace(old, new))['valid'])

    def test_latency_cohort_and_segment_sums_must_agree(self):
        log = append_scope(sample(), 'pipeline_bru', dict(retired=2, complete=2, born_in_window=1,
                           **{'head_state_%d_cycles' % i: 0 for i in range(9)}))
        for i, name in enumerate(LATENCIES):
            value = 8 if i == 8 else 1
            counts = dict(samples=2, sum=value*2, max=value, sum_overflow=0, bin_0_inf=2)
            log = append_scope(log, 'hist_pipeline_bru_' + name, counts)
        self.assertTrue(analyze(log)['valid'])
        bad = log.replace('scope=hist_pipeline_bru_enqueue_retire name=sum value= 16',
                          'scope=hist_pipeline_bru_enqueue_retire name=sum value= 17')
        self.assertFalse(analyze(bad)['valid'])

    def test_unknown_owner_never_produces_a_valid_measurement(self):
        counts = dict.fromkeys(schema('pipeline_integrity', {}), 0)
        counts.update(retired=50, observed_retired=50, complete_retired=40,
                      cancelled_late_events=3, cancelled_late_exu_accept=3)
        log = append_scope(sample(), 'pipeline_integrity', counts)
        self.assertTrue(analyze(log)['valid'])
        self.assertFalse(analyze(log.replace('unmatched_events value= 0', 'unmatched_events value= 1'))['valid'])

    def test_entry_cycles_are_not_reported_as_cpu_stall_fraction(self):
        counts = dict.fromkeys(schema('iq_int_detail', {}), 0)
        counts.update(cycles=100, resident_entry_cycles=210, waiting_operands_entry_cycles=150,
                      accepted_entry_cycles=60)
        result = analyze(append_scope(sample(), 'iq_int_detail', counts))
        self.assertTrue(result['valid'], result)
        self.assertNotIn('iq_int_detail.waiting_operands_entry_cycles_fraction', result['windows'][0]['metrics'])
        self.assertFalse(analyze(append_scope(sample(), 'hist_pipeline_bru_made_up', {'samples': 0}))['valid'])


if __name__ == '__main__':
    unittest.main()
