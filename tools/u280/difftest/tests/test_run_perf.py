import importlib.util
from pathlib import Path
import struct
import sys
import tempfile
import unittest

TOOLS = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(TOOLS))
spec = importlib.util.spec_from_file_location('run_perf', TOOLS/'run_perf.py')
perf = importlib.util.module_from_spec(spec)
spec.loader.exec_module(perf)


def console(iterations=1000, short=False):
    duration = ('ERROR! Must execute for at least 10 secs for a valid result!\n'
                if short else 'Correct operation validated. See README.md for run and reporting rules.\n')
    return (f'Total ticks      : 1273508307\nIterations       : {iterations}\n'
            'seedcrc          : 0xe9f5\n[0]crclist       : 0xe714\n'
            '[0]crcmatrix     : 0x1fd7\n[0]crcstate      : 0x8e3a\n'
            '[0]crcfinal      : 0xd340\n'+duration+
            'U280 timed instructions: 367593101\nU280_PERF_EXIT code=0\n')


class ResultTests(unittest.TestCase):
    def test_valid_result(self):
        result = perf.parse_coremark(console(), 50000000, 1000)
        self.assertTrue(result['functional_pass'])
        self.assertAlmostEqual(result['coremark_per_MHz'], .7852324123)

    def test_crc_failure_is_not_hidden_by_zero_exit(self):
        result = perf.parse_coremark(console().replace('0x8e3a', '0x1234'), 50000000, 1000)
        self.assertFalse(result['functional_pass'])

    def test_nonzero_exit(self):
        self.assertFalse(perf.parse_coremark(console().replace('code=0', 'code=1337'), 50000000, 1000)['functional_pass'])

    def test_missing_or_duplicated_fields_fail_closed(self):
        for text in [console().replace('Total ticks', 'Dropped ticks'), console()+'Total ticks: 4\n']:
            with self.assertRaises(ValueError):
                perf.parse_coremark(text, 50000000, 1000)

    def test_short_functional_smoke_is_explicit(self):
        text = console(1, short=True)
        self.assertFalse(perf.parse_coremark(text, 50000000, 1)['functional_pass'])
        self.assertTrue(perf.parse_coremark(text, 50000000, 1, True)['functional_pass'])

    def test_iteration_mismatch(self):
        self.assertFalse(perf.parse_coremark(console(), 50000000, 100)['functional_pass'])

    def test_clock_continuity_rejects_backpressure(self):
        self.assertTrue(perf.check_clock_continuity(100000, 100002))
        self.assertTrue(perf.check_clock_continuity(100000, 100008))
        self.assertFalse(perf.check_clock_continuity(100000, 100009))
        self.assertFalse(perf.check_clock_continuity(100000, 1900000))
        self.assertFalse(perf.check_clock_continuity(0, 2))
        self.assertFalse(perf.check_clock_continuity(100000, 99999))


class ElfTests(unittest.TestCase):
    def elf(self, address=0x80000000, memory_bytes=16, entry=0x80000000):
        ident = b'\x7fELF\x02\x01\x01'+bytes(9)
        header = struct.pack('<16sHHIQQQIHHHHHH', ident, 2, 243, 1, entry, 64, 0, 0, 64, 56, 1, 0, 0, 0)
        ph = struct.pack('<IIQQQQQQ', 1, 7, 120, address, address, 4, memory_bytes, 4)
        return header+ph+b'ABCD'

    def load(self, data):
        with tempfile.TemporaryDirectory() as tmp:
            p = Path(tmp)/'test.elf'
            p.write_bytes(data)
            return perf.load_elf(p)

    def test_loads_and_zeros_bss(self):
        image, segments = self.load(self.elf())
        self.assertEqual(image[:16], b'ABCD'+bytes(12))
        self.assertEqual(len(image), 1 << 20)
        self.assertEqual(segments[0]['memory_bytes'], 16)

    def test_rejects_address_outside_bar(self):
        with self.assertRaises(ValueError): self.load(self.elf(address=0x80100000))

    def test_rejects_truncated_file(self):
        with self.assertRaises(ValueError): self.load(self.elf()[:-1])

    def test_rejects_wrong_entry(self):
        with self.assertRaises(ValueError): self.load(self.elf(entry=0x80000004))


if __name__ == '__main__':
    unittest.main()
