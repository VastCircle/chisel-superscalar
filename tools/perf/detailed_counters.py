"""Schemas and accounting checks for opt-in detailed pipeline observations."""
import re

REASONS = 'accepted empty redirect older_lane no_preg rob int_iq mem_iq other_iq ldq sq unique other recovery'.split()
STAGES = 'ready selected iq_accept rf_accept exu_accept result completion'.split()
CLASSES = ('alu', 'bru', 'load', 'mgu')
LATENCIES = ('enqueue_ready', 'ready_select', 'select_iq_accept', 'iq_rf_accept',
             'rf_exu_accept', 'execute', 'result_completion', 'completion_retire', 'enqueue_retire')
BIN = re.compile(r'bin_(\d+)_(\d+|inf)$')
HIST_SCOPE = re.compile(
    r'hist_(rename_dispatch_accepted|iq_(int|mem|other)_detail_(resident|ready|accepted)|'
    r'pipeline_(alu|bru|load)_(' + '|'.join(LATENCIES) + r')|'
    r'load_attempt_(s0_s1|s0_s2|s0_s3|s0_writeback))$')


def schema(scope, events):
    if scope == 'rename_dispatch':
        return set(['cycles', 'total_slots', 'offered_slots', 'blocked_slots',
                    'raw_no_preg_slots', 'raw_dispatch_blocked_slots'] +
                   ['reason_' + r + '_slots' for r in REASONS])
    if re.fullmatch(r'iq_(int|mem|other)_detail', scope):
        names = ['cycles', 'resident_entry_cycles']
        names += [r + '_entry_cycles' for r in ('flush', 'waiting_operands', 'no_port',
                                               'not_selected', 'downstream', 'accepted')]
        names += [c + '_' + r for c in CLASSES for r in
                  ('resident_entry_cycles', 'waiting_entry_cycles', 'ready_entry_cycles', 'accepted')]
        names += [p + '_' + r for p in ('store_address', 'store_data') for r in ('ready_entry_cycles', 'accepted')]
        names += ['src%d_%s_wakeups' % (i, kind) for i in range(2) for kind in ('wb', 'fast', 'overlap')]
        if any(name.startswith('src2_') for name in events):
            names += ['src2_%s_wakeups' % kind for kind in ('wb', 'fast', 'overlap')]
        return set(names)
    if scope == 'pipeline_integrity':
        return set('retired observed_retired complete_retired unmatched_events allocation_overlaps cancelled_late_events retired_late_events'.split()) | {
            prefix + stage for prefix in ('unmatched_', 'cancelled_late_', 'retired_late_') for stage in STAGES} | {
                'retired_late_class_' + cls for cls in ('alu', 'bru', 'load', 'store', 'mgu', 'other')}
    if re.fullmatch(r'pipeline_(alu|bru|load)', scope):
        return {'retired', 'complete', 'born_in_window'} | {'head_state_%d_cycles' % i for i in range(9)}
    if scope == 'load_attempt':
        return set('attempts first_issue replay_issue s1_fire s2_fire s3_fire writeback replay_result '
                   'exception_result uncache_result s2_full_forward s2_partial_forward s2_hit_no_forward'.split()) | {
                       'replay_cause_%d' % i for i in range(8)}
    if HIST_SCOPE.fullmatch(scope):
        return {'samples', 'sum', 'max', 'sum_overflow'} | {name for name in events if BIN.fullmatch(name)}
    return None


def validate(counts, check):
    for scope, c in counts.items():
        if HIST_SCOPE.fullmatch(scope):
            bins = sorted((int(BIN.fullmatch(k)[1]), BIN.fullmatch(k)[2], v)
                          for k, v in c.items() if BIN.fullmatch(k))
            good_bins = bool(bins) and bins[0][0] == 0 and bins[-1][1] == 'inf'
            good_bins &= all(hi != 'inf' and int(hi) == bins[i+1][0] and int(hi) > lo
                             for i, (lo, hi, _) in enumerate(bins[:-1]))
            check(good_bins, scope + ' invalid histogram boundaries')
            check(sum(v for _, _, v in bins) == c['samples'], scope + ' histogram sample partition mismatch')
            check(c['sum_overflow'] == 0, scope + ' histogram sum overflow')
            check(c['max'] <= c['sum'], scope + ' maximum exceeds sum')
            if not c['samples']:
                check(c['sum'] == c['max'] == 0, scope + ' nonzero empty histogram')
            if good_bins:
                check(c['sum'] >= sum(lo*v for lo, _, v in bins), scope + ' sum below bin lower bound')
                upper = sum((c['max'] if hi == 'inf' else int(hi)-1)*v for _, hi, v in bins)
                check(c['sum'] <= upper, scope + ' sum exceeds bin upper bound')
        elif scope == 'rename_dispatch':
            check(sum(c['reason_' + r + '_slots'] for r in REASONS) == c['total_slots'],
                  'rename primary-reason partition mismatch')
            check(c['offered_slots'] + c['reason_empty_slots'] == c['total_slots'],
                  'rename offered/empty partition mismatch')
            check(c['blocked_slots'] + c['reason_accepted_slots'] == c['offered_slots'],
                  'rename offered acceptance partition mismatch')
            check(c['cycles'] == counts['core']['cycles'], 'rename cycle window mismatch')
            h = counts.get('hist_rename_dispatch_accepted')
            if h:
                check(h['samples'] == c['cycles'] and h['sum'] == c['reason_accepted_slots'],
                      'rename acceptance histogram mismatch')
        elif re.fullmatch(r'iq_(int|mem|other)_detail', scope):
            check(c['cycles'] == counts['core']['cycles'], scope + ' cycle window mismatch')
            parts = ('flush', 'waiting_operands', 'no_port', 'not_selected', 'downstream', 'accepted')
            check(sum(c[r+'_entry_cycles'] for r in parts) == c['resident_entry_cycles'],
                  scope + ' resident-state partition mismatch')
            for cls in CLASSES:
                check(c[cls+'_waiting_entry_cycles'] + c[cls+'_ready_entry_cycles'] == c[cls+'_resident_entry_cycles'],
                      scope + '.' + cls + ' readiness partition mismatch')
            for name, expected in [('resident', c['resident_entry_cycles']), ('accepted', c['accepted_entry_cycles'])]:
                h = counts.get('hist_' + scope + '_' + name)
                if h:
                    check(h['samples'] == c['cycles'] and h['sum'] == expected, scope + ' histogram sum mismatch')
        elif scope == 'pipeline_integrity':
            check(c['retired'] == counts['core']['retired_instructions'], 'pipeline/core retirement mismatch')
            check(c['observed_retired'] == c['retired'], 'pipeline retirement owner missing')
            check(c['complete_retired'] <= c['observed_retired'], 'pipeline complete sample count out of range')
            check(c['unmatched_events'] == c['allocation_overlaps'] == 0, 'pipeline owner integrity failure')
            check(sum(c['unmatched_' + s] for s in STAGES) == c['unmatched_events'], 'pipeline unmatched stage sum mismatch')
            check(sum(c['cancelled_late_' + s] for s in STAGES) == c['cancelled_late_events'],
                  'pipeline cancelled stage sum mismatch')
            check(sum(c['retired_late_' + s] for s in STAGES) == c['retired_late_events'],
                  'pipeline post-retirement stage sum mismatch')
            check(sum(c['retired_late_class_' + cls] for cls in ('alu', 'bru', 'load', 'store', 'mgu', 'other')) ==
                  c['retired_late_events'], 'pipeline post-retirement class sum mismatch')
        elif re.fullmatch(r'pipeline_(alu|bru|load)', scope):
            check(c['complete'] <= c['retired'] and c['born_in_window'] <= c['complete'],
                  scope + ' complete cohort out of range')
            sums = []
            for name in LATENCIES:
                h = counts.get('hist_' + scope + '_' + name)
                if h:
                    check(h['samples'] == c['complete'], scope + ' latency cohort mismatch')
                    sums.append(h['sum'])
            if len(sums) == len(LATENCIES):
                check(sum(sums[:-1]) == sums[-1], scope + ' latency segment sum mismatch')
            head_name = 'head_wait_' + scope.removeprefix('pipeline_') + '_cycles'
            head = counts.get('rob_recovery', {})
            if head_name in head:
                check(sum(c['head_state_%d_cycles' % i] for i in range(9)) == head[head_name],
                      scope + ' head-state partition mismatch')
        elif scope == 'load_attempt':
            check(c['first_issue'] + c['replay_issue'] == c['attempts'], 'load issue-source partition mismatch')
            check(sum(c['replay_cause_%d' % i] for i in range(8)) == c['replay_result'],
                  'load replay cause partition mismatch')
            for interval, ending in [('s0_s1', 's1_fire'), ('s0_s2', 's2_fire'),
                                     ('s0_s3', 's3_fire'), ('s0_writeback', 'writeback')]:
                h = counts.get('hist_load_attempt_' + interval)
                if h:
                    check(h['samples'] == c[ending], 'load attempt histogram sample mismatch')


def add_metrics(counts, metrics, ratio):
    for scope, c in counts.items():
        if HIST_SCOPE.fullmatch(scope):
            metrics[scope + '.mean'] = ratio(c['sum'], c['samples'])
            metrics[scope + '.max'] = ratio(c['max'], 1)
        elif re.fullmatch(r'pipeline_(alu|bru|load)', scope):
            metrics[scope + '.coverage_rate'] = ratio(c['complete'], c['retired'])
        elif scope == 'rename_dispatch':
            for reason in REASONS:
                metrics['rename_dispatch.' + reason + '_slot_fraction'] = ratio(c['reason_'+reason+'_slots'], c['total_slots'])
