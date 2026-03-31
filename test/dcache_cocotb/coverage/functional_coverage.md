# Functional Coverage

- Covered bins: 16/18
- Coverage: 88.89%

- Scenarios exercised:
  - test_load_miss_refill_then_hit
  - test_store_hit_updates_subsequent_load
  - test_store_miss_refill_success
  - test_secondary_load_merge_uses_single_acquire
  - test_dirty_eviction_writes_back_dirty_line
  - test_load_replay_when_mshrs_full_known_issue
  - test_store_replay_when_mshrs_full_known_issue

## scenario

- `load_miss_refill_hit`: 1 (covered)
- `store_hit_update`: 1 (covered)
- `store_miss_refill_success`: 1 (covered)
- `secondary_load_merge`: 1 (covered)
- `dirty_eviction_writeback`: 1 (covered)

## load_response

- `hit`: 5 (covered)
- `miss`: 42 (covered)
- `replay`: 0 (missing)

## store_response

- `hit`: 5 (covered)
- `refill_success`: 1 (covered)
- `replay`: 0 (missing)

## known_issue

- `load_mshr_full_missing_replay`: 1 (covered)
- `store_mshr_full_missing_replay`: 1 (covered)

## tilelink

- `a_acquire_block`: 41 (covered)
- `c_release_data`: 1 (covered)
- `d_grant_data`: 9 (covered)
- `d_release_ack`: 1 (covered)
- `e_grant_ack`: 9 (covered)
