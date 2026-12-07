import atexit
import json
import os
from collections import Counter, defaultdict, deque
from pathlib import Path

import cocotb
from cocotb.clock import Clock
from cocotb.triggers import ClockCycles, ReadOnly, ReadWrite, RisingEdge


TL_ACQUIRE_BLOCK = 6
TL_GRANT_DATA = 5
TL_RELEASE_DATA = 7
TL_PROBE_ACK = 4
TL_PROBE_ACK_DATA = 5
TL_RELEASE_ACK = 6
TL_TO_T = 0

LINE_BYTES = 64
WORD_BYTES = 8
WORDS_PER_LINE = LINE_BYTES // WORD_BYTES
LINE_MASK = LINE_BYTES - 1
BEAT_SIZE = 3
SET_STRIDE = 1 << 13
MSHR_COUNT = 16

COVERAGE_DIR = Path(os.environ.get("DCACHE_COVERAGE_DIR", "coverage"))
FUNCTIONAL_COVERAGE_JSON = COVERAGE_DIR / "functional_coverage.json"
FUNCTIONAL_COVERAGE_MD = COVERAGE_DIR / "functional_coverage.md"


class FunctionalCoverage:
    EXPECTED_BINS = {
        "scenario": [
            "load_miss_refill_hit",
            "store_hit_update",
            "store_miss_refill_success",
            "secondary_load_merge",
            "dirty_eviction_writeback",
            "partial_store_mask",
            "concurrent_load_miss_multi_line",
            "dirty_eviction_release_ack_delay",
        ],
        "load_response": ["hit", "miss", "replay"],
        "store_response": ["hit", "refill_success", "replay"],
        "known_issue": [
            "load_mshr_full_missing_replay",
            "store_mshr_full_missing_replay",
        ],
        "tilelink": [
            "a_acquire_block",
            "c_release_data",
            "d_grant_data",
            "d_release_ack",
            "e_grant_ack",
        ],
    }

    def __init__(self, coverage_dir: Path):
        self.coverage_dir = coverage_dir
        self.bins = defaultdict(Counter)
        self.test_notes = []

    def cover(self, category: str, bin_name: str, amount: int = 1):
        self.bins[category][bin_name] += amount

    def note_test(self, name: str):
        if name not in self.test_notes:
            self.test_notes.append(name)

    def snapshot(self):
        covered = 0
        total = 0
        summary = {}
        for category, expected_bins in self.EXPECTED_BINS.items():
            category_counts = dict(self.bins[category])
            category_summary = {}
            for bin_name in expected_bins:
                count = category_counts.get(bin_name, 0)
                category_summary[bin_name] = count
                total += 1
                if count > 0:
                    covered += 1
            summary[category] = category_summary

        percentage = 100.0 if total == 0 else covered * 100.0 / total
        return {
            "covered_bins": covered,
            "total_bins": total,
            "coverage_percent": round(percentage, 2),
            "tests": list(self.test_notes),
            "categories": summary,
        }

    def emit(self):
        self.coverage_dir.mkdir(parents=True, exist_ok=True)
        snapshot = self.snapshot()
        FUNCTIONAL_COVERAGE_JSON.write_text(json.dumps(snapshot, indent=2, sort_keys=True))

        lines = [
            "# Functional Coverage",
            "",
            f"- Covered bins: {snapshot['covered_bins']}/{snapshot['total_bins']}",
            f"- Coverage: {snapshot['coverage_percent']}%",
            "",
        ]

        if snapshot["tests"]:
            lines.append("- Scenarios exercised:")
            for test_name in snapshot["tests"]:
                lines.append(f"  - {test_name}")
            lines.append("")

        for category, bins in snapshot["categories"].items():
            lines.append(f"## {category}")
            lines.append("")
            for bin_name, count in bins.items():
                status = "covered" if count > 0 else "missing"
                lines.append(f"- `{bin_name}`: {count} ({status})")
            lines.append("")

        FUNCTIONAL_COVERAGE_MD.write_text("\n".join(lines).rstrip() + "\n")


COVERAGE = FunctionalCoverage(COVERAGE_DIR)
atexit.register(COVERAGE.emit)


def line_addr(addr: int) -> int:
    return addr & ~LINE_MASK


def word_index(addr: int) -> int:
    return (addr & LINE_MASK) // WORD_BYTES


def beat_count(size: int) -> int:
    return 1 if size <= BEAT_SIZE else 1 << (size - BEAT_SIZE)


def build_line_words(seed: int):
    return [(seed + i) & ((1 << 64) - 1) for i in range(WORDS_PER_LINE)]


def apply_byte_mask(original: int, data: int, byte_mask: int) -> int:
    merged = original
    for byte in range(WORD_BYTES):
        if (byte_mask >> byte) & 1:
            mask = 0xFF << (8 * byte)
            merged = (merged & ~mask) | (data & mask)
    return merged & ((1 << 64) - 1)


def merge_store_into_line(addr: int, data: int, byte_mask: int):
    base = line_addr(addr)
    offset = addr & LINE_MASK
    line_data = 0
    line_mask = 0
    for byte in range(WORD_BYTES):
        if (byte_mask >> byte) & 1:
            value = (data >> (8 * byte)) & 0xFF
            pos = offset + byte
            line_data |= value << (8 * pos)
            line_mask |= 1 << pos
    return base, line_data, line_mask


class TLMemoryModel:
    def __init__(self, dut, *, grant_delay_cycles: int = 0, release_ack_delay_cycles: int = 0):
        self.dut = dut
        self.grant_delay_cycles = grant_delay_cycles
        self.release_ack_delay_cycles = release_ack_delay_cycles
        self.cycle = 0
        self.lines = {}
        self.pending_d = deque()
        self.active_d = None
        self.active_release = None
        self.acquire_log = []
        self.release_log = []
        self.finish_log = []
        self.acquire_count_by_line = defaultdict(int)

    def preload_line(self, addr: int, words):
        assert len(words) == WORDS_PER_LINE
        self.lines[line_addr(addr)] = [word & ((1 << 64) - 1) for word in words]

    def read_word(self, addr: int) -> int:
        base = line_addr(addr)
        if base not in self.lines:
            self.lines[base] = [0] * WORDS_PER_LINE
        return self.lines[base][word_index(addr)]

    def line_words(self, addr: int):
        base = line_addr(addr)
        if base not in self.lines:
            self.lines[base] = [0] * WORDS_PER_LINE
        return list(self.lines[base])

    def _ensure_line(self, addr: int):
        base = line_addr(addr)
        if base not in self.lines:
            self.lines[base] = [0] * WORDS_PER_LINE
        return base, self.lines[base]

    def _enqueue_d_response(self, *, opcode: int, param: int, size: int, source: int, sink: int, beats, delay: int):
        self.pending_d.append(
            {
                "opcode": opcode,
                "param": param,
                "size": size,
                "source": source,
                "sink": sink,
                "beats": list(beats),
                "index": 0,
                "ready_cycle": self.cycle + delay,
            }
        )

    def _queue_grant(self, addr: int, source: int, size: int):
        base, words = self._ensure_line(addr)
        self.acquire_count_by_line[base] += 1
        self._enqueue_d_response(
            opcode=TL_GRANT_DATA,
            param=TL_TO_T,
            size=size,
            source=source,
            sink=0,
            beats=words[:beat_count(size)],
            delay=self.grant_delay_cycles,
        )

    def _queue_release_ack(self, source: int, size: int):
        self._enqueue_d_response(
            opcode=TL_RELEASE_ACK,
            param=0,
            size=size,
            source=source,
            sink=0,
            beats=[0],
            delay=self.release_ack_delay_cycles,
        )

    def _drive_idle(self):
        self.dut.io_mem_a_ready.value = 1
        self.dut.io_mem_b_valid.value = 0
        self.dut.io_mem_b_bits_opcode.value = 0
        self.dut.io_mem_b_bits_param.value = 0
        self.dut.io_mem_b_bits_size.value = 0
        self.dut.io_mem_b_bits_source.value = 0
        self.dut.io_mem_b_bits_address.value = 0
        self.dut.io_mem_b_bits_mask.value = 0
        self.dut.io_mem_b_bits_data.value = 0
        self.dut.io_mem_b_bits_corrupt.value = 0
        self.dut.io_mem_c_ready.value = 1
        self.dut.io_mem_d_valid.value = 0
        self.dut.io_mem_d_bits_opcode.value = 0
        self.dut.io_mem_d_bits_param.value = 0
        self.dut.io_mem_d_bits_size.value = 0
        self.dut.io_mem_d_bits_source.value = 0
        self.dut.io_mem_d_bits_sink.value = 0
        self.dut.io_mem_d_bits_denied.value = 0
        self.dut.io_mem_d_bits_data.value = 0
        self.dut.io_mem_d_bits_corrupt.value = 0
        self.dut.io_mem_e_ready.value = 1

    def _activate_ready_response(self):
        if self.active_d is None and self.pending_d and self.pending_d[0]["ready_cycle"] <= self.cycle:
            self.active_d = self.pending_d.popleft()

    def _drive_d(self):
        if self.active_d is None:
            self.dut.io_mem_d_valid.value = 0
            self.dut.io_mem_d_bits_opcode.value = 0
            self.dut.io_mem_d_bits_param.value = 0
            self.dut.io_mem_d_bits_size.value = 0
            self.dut.io_mem_d_bits_source.value = 0
            self.dut.io_mem_d_bits_sink.value = 0
            self.dut.io_mem_d_bits_denied.value = 0
            self.dut.io_mem_d_bits_data.value = 0
            self.dut.io_mem_d_bits_corrupt.value = 0
            return

        beat = self.active_d["beats"][self.active_d["index"]]
        self.dut.io_mem_d_valid.value = 1
        self.dut.io_mem_d_bits_opcode.value = self.active_d["opcode"]
        self.dut.io_mem_d_bits_param.value = self.active_d["param"]
        self.dut.io_mem_d_bits_size.value = self.active_d["size"]
        self.dut.io_mem_d_bits_source.value = self.active_d["source"]
        self.dut.io_mem_d_bits_sink.value = self.active_d["sink"]
        self.dut.io_mem_d_bits_denied.value = 0
        self.dut.io_mem_d_bits_data.value = beat
        self.dut.io_mem_d_bits_corrupt.value = 0

    async def run(self):
        self._drive_idle()
        while True:
            self._activate_ready_response()
            self._drive_d()

            await RisingEdge(self.dut.clock)
            self.cycle += 1

            if int(self.dut.io_mem_a_valid.value) and int(self.dut.io_mem_a_ready.value):
                opcode = int(self.dut.io_mem_a_bits_opcode.value)
                if opcode != TL_ACQUIRE_BLOCK:
                    raise AssertionError(f"unexpected TL-A opcode {opcode}")
                address = int(self.dut.io_mem_a_bits_address.value)
                source = int(self.dut.io_mem_a_bits_source.value)
                size = int(self.dut.io_mem_a_bits_size.value)
                self.acquire_log.append(
                    {
                        "cycle": self.cycle,
                        "address": address,
                        "source": source,
                        "size": size,
                    }
                )
                COVERAGE.cover("tilelink", "a_acquire_block")
                self._queue_grant(addr=address, source=source, size=size)

            if int(self.dut.io_mem_c_valid.value) and int(self.dut.io_mem_c_ready.value):
                opcode = int(self.dut.io_mem_c_bits_opcode.value)
                size = int(self.dut.io_mem_c_bits_size.value)
                beats = beat_count(size)
                if opcode == TL_RELEASE_DATA:
                    if self.active_release is None:
                        self.active_release = {
                            "address": int(self.dut.io_mem_c_bits_address.value),
                            "source": int(self.dut.io_mem_c_bits_source.value),
                            "size": size,
                            "beats": [],
                            "expected": beats,
                        }
                    self.active_release["beats"].append(int(self.dut.io_mem_c_bits_data.value))
                    if len(self.active_release["beats"]) == self.active_release["expected"]:
                        base = line_addr(self.active_release["address"])
                        words = self.active_release["beats"][:WORDS_PER_LINE]
                        if len(words) < WORDS_PER_LINE:
                            words.extend([0] * (WORDS_PER_LINE - len(words)))
                        self.lines[base] = words
                        self.release_log.append(
                            {
                                "cycle": self.cycle,
                                "address": self.active_release["address"],
                                "source": self.active_release["source"],
                                "size": self.active_release["size"],
                                "words": list(words),
                            }
                        )
                        COVERAGE.cover("tilelink", "c_release_data")
                        self._queue_release_ack(
                            source=self.active_release["source"],
                            size=self.active_release["size"],
                        )
                        self.active_release = None
                elif opcode in (TL_PROBE_ACK, TL_PROBE_ACK_DATA):
                    pass
                else:
                    raise AssertionError(f"unexpected TL-C opcode {opcode}")

            if self.active_d is not None and int(self.dut.io_mem_d_valid.value) and int(self.dut.io_mem_d_ready.value):
                if self.active_d["index"] == 0:
                    if self.active_d["opcode"] == TL_GRANT_DATA:
                        COVERAGE.cover("tilelink", "d_grant_data")
                    elif self.active_d["opcode"] == TL_RELEASE_ACK:
                        COVERAGE.cover("tilelink", "d_release_ack")

                self.active_d["index"] += 1
                if self.active_d["index"] >= len(self.active_d["beats"]):
                    self.active_d = None

            if int(self.dut.io_mem_e_valid.value) and int(self.dut.io_mem_e_ready.value):
                self.finish_log.append({"cycle": self.cycle, "sink": int(self.dut.io_mem_e_bits_sink.value)})
                COVERAGE.cover("tilelink", "e_grant_ack")


async def reset_dut(dut):
    cocotb.start_soon(Clock(dut.clock, 1, units="ns").start())

    dut.reset.value = 1
    dut.io_flush.value = 0

    dut.io_load_0_to_dcache_s0_valid.value = 0
    dut.io_load_0_to_dcache_s0_vaddr.value = 0
    dut.io_load_0_to_dcache_s1_paddr.value = 0
    dut.io_load_0_to_dcache_s1_kill.value = 0
    dut.io_load_0_to_dcache_s2_kill.value = 0

    dut.io_store_valid.value = 0
    dut.io_store_bits_paddr.value = 0
    dut.io_store_bits_data.value = 0
    dut.io_store_bits_mask.value = 0
    dut.io_store_bits_id.value = 0

    await ClockCycles(dut.clock, 5)
    dut.reset.value = 0
    await ClockCycles(dut.clock, 2)


async def issue_load(dut, addr: int):
    for _ in range(8):
        await ReadOnly()
        if (
            int(dut.io_load_0_from_dcache_s2_hit.value) == 0
            and int(dut.io_load_0_from_dcache_s2_miss.value) == 0
            and int(dut.io_load_0_from_dcache_s2_replay.value) == 0
        ):
            break
        await RisingEdge(dut.clock)

    await ReadWrite()
    dut.io_load_0_to_dcache_s0_vaddr.value = addr
    dut.io_load_0_to_dcache_s0_valid.value = 1
    await RisingEdge(dut.clock)
    dut.io_load_0_to_dcache_s0_valid.value = 0
    dut.io_load_0_to_dcache_s1_paddr.value = addr


async def wait_for_load_result(dut, timeout_cycles: int = 80):
    for _ in range(timeout_cycles):
        await RisingEdge(dut.clock)
        await ReadOnly()
        hit = int(dut.io_load_0_from_dcache_s2_hit.value)
        miss = int(dut.io_load_0_from_dcache_s2_miss.value)
        replay = int(dut.io_load_0_from_dcache_s2_replay.value)
        if hit or miss or replay:
            if hit:
                COVERAGE.cover("load_response", "hit")
            if miss:
                COVERAGE.cover("load_response", "miss")
            if replay:
                COVERAGE.cover("load_response", "replay")
            return {
                "hit": hit,
                "miss": miss,
                "replay": replay,
                "data": int(dut.io_load_0_from_dcache_s2_data.value),
                "mshr_id": int(dut.io_load_0_from_dcache_s2_mshr_id.value),
            }
    raise AssertionError("load response timed out")


async def load_once(dut, addr: int, *, timeout_cycles: int = 80):
    await issue_load(dut, addr)
    return await wait_for_load_result(dut, timeout_cycles=timeout_cycles)


async def issue_store(dut, paddr: int, line_data: int, line_mask: int, store_id: int = 0):
    await ReadWrite()
    while not int(dut.io_store_ready.value):
        await RisingEdge(dut.clock)

    dut.io_store_bits_paddr.value = paddr
    dut.io_store_bits_data.value = line_data
    dut.io_store_bits_mask.value = line_mask
    dut.io_store_bits_id.value = store_id
    dut.io_store_valid.value = 1
    await RisingEdge(dut.clock)
    dut.io_store_valid.value = 0


async def wait_for_store_resp(dut, timeout_cycles: int = 120):
    for _ in range(timeout_cycles):
        await RisingEdge(dut.clock)
        await ReadOnly()
        if int(dut.io_store_resp_valid.value):
            hit = int(dut.io_store_resp_bits_hit.value)
            refill_success = int(dut.io_store_resp_bits_refill_success.value)
            replay = int(dut.io_store_resp_bits_replay.value)
            if hit:
                COVERAGE.cover("store_response", "hit")
            if refill_success:
                COVERAGE.cover("store_response", "refill_success")
            if replay:
                COVERAGE.cover("store_response", "replay")
            return {
                "id": int(dut.io_store_resp_bits_id.value),
                "hit": hit,
                "refill_success": refill_success,
                "replay": replay,
            }
    raise AssertionError("store response timed out")


async def warm_line_via_load(dut, mem: TLMemoryModel, addr: int, words, *, settle_cycles: int = 20):
    mem.preload_line(addr, words)
    miss_resp = await load_once(dut, addr)
    assert miss_resp["miss"] == 1, miss_resp
    assert miss_resp["replay"] == 0, miss_resp
    await ClockCycles(dut.clock, settle_cycles)


async def make_dirty_line(dut, mem: TLMemoryModel, addr: int, words, dirty_word: int, store_id: int):
    await warm_line_via_load(dut, mem, addr, words)
    store_base, line_data, line_mask = merge_store_into_line(addr, dirty_word, 0xFF)
    await issue_store(dut, store_base, line_data, line_mask, store_id=store_id)
    store_resp = await wait_for_store_resp(dut)
    assert store_resp["hit"] == 1, store_resp
    assert store_resp["refill_success"] == 0, store_resp
    assert store_resp["replay"] == 0, store_resp
    await ClockCycles(dut.clock, 4)

    expected_words = list(words)
    expected_words[word_index(addr)] = dirty_word
    return expected_words


async def wait_for_acquires(mem: TLMemoryModel, expected_count: int, *, timeout_cycles: int = 80):
    for _ in range(timeout_cycles):
        if len(mem.acquire_log) >= expected_count:
            return
        await RisingEdge(mem.dut.clock)
    raise AssertionError(
        f"expected at least {expected_count} acquires, got {len(mem.acquire_log)}"
    )


@cocotb.test()
async def test_load_miss_refill_then_hit(dut):
    COVERAGE.note_test("test_load_miss_refill_then_hit")
    mem = TLMemoryModel(dut)
    cocotb.start_soon(mem.run())
    await reset_dut(dut)

    target_addr = 0x1000 + 3 * WORD_BYTES
    expected_words = build_line_words(0x1000_0000_0000_0000)
    await warm_line_via_load(dut, mem, target_addr, expected_words)

    second_resp = await load_once(dut, target_addr)
    assert second_resp["hit"] == 1, second_resp
    assert second_resp["miss"] == 0, second_resp
    assert second_resp["data"] == expected_words[word_index(target_addr)], second_resp
    assert mem.acquire_count_by_line[line_addr(target_addr)] == 1

    COVERAGE.cover("scenario", "load_miss_refill_hit")


@cocotb.test()
async def test_store_hit_updates_subsequent_load(dut):
    COVERAGE.note_test("test_store_hit_updates_subsequent_load")
    mem = TLMemoryModel(dut)
    cocotb.start_soon(mem.run())
    await reset_dut(dut)

    target_addr = 0x2000 + 5 * WORD_BYTES
    original_words = build_line_words(0x2000_0000_0000_0000)
    await warm_line_via_load(dut, mem, target_addr, original_words)

    store_data = 0xDEAD_BEEF_CAFE_BABE
    store_base, store_line_data, store_line_mask = merge_store_into_line(target_addr, store_data, 0xFF)
    await issue_store(dut, store_base, store_line_data, store_line_mask, store_id=1)
    store_resp = await wait_for_store_resp(dut)
    assert store_resp["hit"] == 1, store_resp
    assert store_resp["refill_success"] == 0, store_resp
    assert store_resp["replay"] == 0, store_resp
    assert store_resp["id"] == 1, store_resp

    await ClockCycles(dut.clock, 6)

    load_resp = await load_once(dut, target_addr)
    assert load_resp["hit"] == 1, load_resp
    assert load_resp["data"] == store_data, load_resp

    COVERAGE.cover("scenario", "store_hit_update")


@cocotb.test()
async def test_store_miss_refill_success(dut):
    COVERAGE.note_test("test_store_miss_refill_success")
    mem = TLMemoryModel(dut, grant_delay_cycles=4)
    cocotb.start_soon(mem.run())
    await reset_dut(dut)

    target_addr = 0x3000 + 2 * WORD_BYTES
    original_words = build_line_words(0x3000_0000_0000_0000)
    mem.preload_line(target_addr, original_words)

    store_data = 0x1122_3344_5566_7788
    store_base, store_line_data, store_line_mask = merge_store_into_line(target_addr, store_data, 0xFF)
    await issue_store(dut, store_base, store_line_data, store_line_mask, store_id=2)
    store_resp = await wait_for_store_resp(dut, timeout_cycles=160)
    assert store_resp["hit"] == 0, store_resp
    assert store_resp["refill_success"] == 1, store_resp
    assert store_resp["replay"] == 0, store_resp
    assert store_resp["id"] == 2, store_resp

    await ClockCycles(dut.clock, 12)

    load_resp = await load_once(dut, target_addr)
    assert load_resp["hit"] == 1, load_resp
    assert load_resp["data"] == store_data, load_resp
    assert mem.acquire_count_by_line[line_addr(target_addr)] == 1
    assert mem.read_word(target_addr) == original_words[word_index(target_addr)]

    COVERAGE.cover("scenario", "store_miss_refill_success")


@cocotb.test()
async def test_secondary_load_merge_uses_single_acquire(dut):
    COVERAGE.note_test("test_secondary_load_merge_uses_single_acquire")
    mem = TLMemoryModel(dut, grant_delay_cycles=6)
    cocotb.start_soon(mem.run())
    await reset_dut(dut)

    target_addr = 0x4000 + WORD_BYTES
    expected_words = build_line_words(0x4000_0000_0000_0000)
    mem.preload_line(target_addr, expected_words)

    first_resp = await load_once(dut, target_addr, timeout_cycles=40)
    assert first_resp["miss"] == 1, first_resp
    assert first_resp["replay"] == 0, first_resp

    second_resp = await load_once(dut, target_addr, timeout_cycles=40)
    assert second_resp["miss"] == 1, second_resp
    assert second_resp["replay"] == 0, second_resp
    assert second_resp["mshr_id"] == first_resp["mshr_id"], (first_resp, second_resp)
    assert mem.acquire_count_by_line[line_addr(target_addr)] == 1

    await ClockCycles(dut.clock, 20)

    final_resp = await load_once(dut, target_addr)
    assert final_resp["hit"] == 1, final_resp
    assert final_resp["data"] == expected_words[word_index(target_addr)], final_resp

    COVERAGE.cover("scenario", "secondary_load_merge")


@cocotb.test()
async def test_dirty_eviction_writes_back_dirty_line(dut):
    COVERAGE.note_test("test_dirty_eviction_writes_back_dirty_line")
    mem = TLMemoryModel(dut)
    cocotb.start_soon(mem.run())
    await reset_dut(dut)

    base_addr = 0x40
    dirty_expectations = {}

    for idx in range(4):
        addr = base_addr + idx * SET_STRIDE
        words = build_line_words(0x5000_0000_0000_0000 + idx * 0x100)
        dirty_word = 0xA000_0000_0000_0000 + idx
        dirty_expectations[line_addr(addr)] = await make_dirty_line(
            dut,
            mem,
            addr,
            words,
            dirty_word,
            store_id=idx,
        )

    eviction_addr = base_addr + 4 * SET_STRIDE
    eviction_words = build_line_words(0x5000_0000_0000_1000)
    mem.preload_line(eviction_addr, eviction_words)

    miss_resp = await load_once(dut, eviction_addr)
    assert miss_resp["miss"] == 1, miss_resp
    assert miss_resp["replay"] == 0, miss_resp

    await ClockCycles(dut.clock, 30)

    hit_resp = await load_once(dut, eviction_addr)
    assert hit_resp["hit"] == 1, hit_resp
    assert hit_resp["data"] == eviction_words[word_index(eviction_addr)], hit_resp

    assert len(mem.release_log) == 1, mem.release_log
    release = mem.release_log[0]
    evicted_base = line_addr(release["address"])
    assert evicted_base in dirty_expectations, release
    assert release["words"] == dirty_expectations[evicted_base], release
    assert mem.line_words(evicted_base) == dirty_expectations[evicted_base]

    COVERAGE.cover("scenario", "dirty_eviction_writeback")


@cocotb.test()
async def test_partial_store_mask_updates_only_selected_bytes(dut):
    COVERAGE.note_test("test_partial_store_mask_updates_only_selected_bytes")
    mem = TLMemoryModel(dut)
    cocotb.start_soon(mem.run())
    await reset_dut(dut)

    target_addr = 0x6000 + 4 * WORD_BYTES
    original_words = build_line_words(0x6100_0000_0000_0000)
    await warm_line_via_load(dut, mem, target_addr, original_words)

    store_data = 0xAA55_CC33_8877_6611
    byte_mask = 0b0011_1100
    store_base, store_line_data, store_line_mask = merge_store_into_line(target_addr, store_data, byte_mask)
    await issue_store(dut, store_base, store_line_data, store_line_mask, store_id=5)
    store_resp = await wait_for_store_resp(dut)
    assert store_resp["hit"] == 1, store_resp
    assert store_resp["refill_success"] == 0, store_resp
    assert store_resp["replay"] == 0, store_resp
    assert store_resp["id"] == 5, store_resp

    await ClockCycles(dut.clock, 6)

    load_resp = await load_once(dut, target_addr)
    expected_word = apply_byte_mask(original_words[word_index(target_addr)], store_data, byte_mask)
    assert load_resp["hit"] == 1, load_resp
    assert load_resp["data"] == expected_word, (load_resp, hex(expected_word))

    COVERAGE.cover("scenario", "partial_store_mask")


@cocotb.test()
async def test_concurrent_load_misses_allocate_distinct_mshrs(dut):
    COVERAGE.note_test("test_concurrent_load_misses_allocate_distinct_mshrs")
    mem = TLMemoryModel(dut, grant_delay_cycles=12)
    cocotb.start_soon(mem.run())
    await reset_dut(dut)

    first_addr = 0x7000 + WORD_BYTES
    second_addr = 0x8000 + 6 * WORD_BYTES
    first_words = build_line_words(0x7100_0000_0000_0000)
    second_words = build_line_words(0x7200_0000_0000_0000)
    mem.preload_line(first_addr, first_words)
    mem.preload_line(second_addr, second_words)

    await issue_load(dut, first_addr)
    await issue_load(dut, second_addr)

    first_resp = await wait_for_load_result(dut, timeout_cycles=40)
    second_resp = await wait_for_load_result(dut, timeout_cycles=40)
    assert first_resp["miss"] == 1, first_resp
    assert second_resp["miss"] == 1, second_resp
    assert first_resp["replay"] == 0, first_resp
    assert second_resp["replay"] == 0, second_resp
    assert first_resp["mshr_id"] != second_resp["mshr_id"], (first_resp, second_resp)

    await wait_for_acquires(mem, 2)
    seen_lines = {line_addr(entry["address"]) for entry in mem.acquire_log[:2]}
    assert seen_lines == {line_addr(first_addr), line_addr(second_addr)}, mem.acquire_log

    await ClockCycles(dut.clock, 32)

    first_hit = await load_once(dut, first_addr)
    second_hit = await load_once(dut, second_addr)
    assert first_hit["hit"] == 1, first_hit
    assert second_hit["hit"] == 1, second_hit
    assert first_hit["data"] == first_words[word_index(first_addr)], first_hit
    assert second_hit["data"] == second_words[word_index(second_addr)], second_hit

    COVERAGE.cover("scenario", "concurrent_load_miss_multi_line")


@cocotb.test()
async def test_dirty_eviction_completes_with_delayed_release_ack(dut):
    COVERAGE.note_test("test_dirty_eviction_completes_with_delayed_release_ack")
    mem = TLMemoryModel(dut, release_ack_delay_cycles=10)
    cocotb.start_soon(mem.run())
    await reset_dut(dut)

    base_addr = 0xC0
    dirty_expectations = {}
    for idx in range(4):
        addr = base_addr + idx * SET_STRIDE
        words = build_line_words(0x7300_0000_0000_0000 + idx * 0x100)
        dirty_word = 0xB000_0000_0000_0000 + idx
        dirty_expectations[line_addr(addr)] = await make_dirty_line(
            dut,
            mem,
            addr,
            words,
            dirty_word,
            store_id=8 + idx,
        )

    eviction_addr = base_addr + 4 * SET_STRIDE
    eviction_words = build_line_words(0x7300_0000_0000_1000)
    mem.preload_line(eviction_addr, eviction_words)

    miss_resp = await load_once(dut, eviction_addr)
    assert miss_resp["miss"] == 1, miss_resp
    assert miss_resp["replay"] == 0, miss_resp

    await ClockCycles(dut.clock, 48)

    assert len(mem.release_log) == 1, mem.release_log
    assert len(mem.finish_log) >= 5, mem.finish_log

    hit_resp = await load_once(dut, eviction_addr)
    assert hit_resp["hit"] == 1, hit_resp
    assert hit_resp["data"] == eviction_words[word_index(eviction_addr)], hit_resp

    release = mem.release_log[0]
    evicted_base = line_addr(release["address"])
    assert release["words"] == dirty_expectations[evicted_base], release

    COVERAGE.cover("scenario", "dirty_eviction_release_ack_delay")


@cocotb.test(expect_fail=True)
async def test_load_replay_when_mshrs_full_known_issue(dut):
    COVERAGE.note_test("test_load_replay_when_mshrs_full_known_issue")
    mem = TLMemoryModel(dut, grant_delay_cycles=120)
    cocotb.start_soon(mem.run())
    await reset_dut(dut)

    base_addr = 0x8000
    for idx in range(MSHR_COUNT):
        addr = base_addr + idx * LINE_BYTES
        mem.preload_line(addr, build_line_words(0x6000_0000_0000_0000 + idx * 0x100))
        resp = await load_once(dut, addr, timeout_cycles=40)
        assert resp["miss"] == 1, resp
        assert resp["replay"] == 0, resp

    replay_addr = base_addr + MSHR_COUNT * LINE_BYTES
    mem.preload_line(replay_addr, build_line_words(0x6000_0000_0000_2000))
    replay_resp = await load_once(dut, replay_addr, timeout_cycles=40)
    try:
        assert replay_resp["replay"] == 1, replay_resp
        assert len(mem.acquire_log) == MSHR_COUNT, mem.acquire_log
    except AssertionError:
        COVERAGE.cover("known_issue", "load_mshr_full_missing_replay")
        raise


@cocotb.test(expect_fail=True)
async def test_store_replay_when_mshrs_full_known_issue(dut):
    COVERAGE.note_test("test_store_replay_when_mshrs_full_known_issue")
    mem = TLMemoryModel(dut, grant_delay_cycles=120)
    cocotb.start_soon(mem.run())
    await reset_dut(dut)

    base_addr = 0xA000
    for idx in range(MSHR_COUNT):
        addr = base_addr + idx * LINE_BYTES
        mem.preload_line(addr, build_line_words(0x7000_0000_0000_0000 + idx * 0x100))
        resp = await load_once(dut, addr, timeout_cycles=40)
        assert resp["miss"] == 1, resp
        assert resp["replay"] == 0, resp

    replay_addr = base_addr + MSHR_COUNT * LINE_BYTES
    store_data = 0x8877_6655_4433_2211
    store_base, line_data, line_mask = merge_store_into_line(replay_addr, store_data, 0xFF)
    await issue_store(dut, store_base, line_data, line_mask, store_id=3)
    try:
        store_resp = await wait_for_store_resp(dut, timeout_cycles=60)
        assert store_resp["hit"] == 0, store_resp
        assert store_resp["refill_success"] == 0, store_resp
        assert store_resp["replay"] == 1, store_resp
        assert len(mem.acquire_log) == MSHR_COUNT, mem.acquire_log
    except AssertionError:
        COVERAGE.cover("known_issue", "store_mshr_full_missing_replay")
        raise
