import random
import tempfile
import unittest
from pathlib import Path

from wingo import load, examples, analyze, correlations


def records(digits):
    return {f"2026123010005{i:04}": d for i, d in enumerate(digits, 1)}


class ResearchTests(unittest.TestCase):
    def test_import(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "history.csv"
            header = "period_id,room,digit,size,collected_at\n"
            line = "20261230100050001,30S,5,BIG,2026-12-30T01:00Z\n"
            path.write_text(header + line * 2)
            self.assertEqual(load(path)["30S"], records([5]))
            for bad in (line.replace(",5,", ",6,"), line.replace("BIG", "SMALL"),
                        line.replace("30S", "1M"), line.replace("20261230", "20261231E")):
                path.write_text(header + line + bad)
                with self.assertRaises(ValueError):
                    load(path)

    def test_no_future_or_gap_leakage(self):
        data = records([0] * 12 + [9] * 13)
        del data["20261230100050014"]
        data["20261231100050001"] = 1
        x, y, tail, _ = examples(data)
        self.assertEqual(y.tolist(), [1])
        self.assertFalse(x[0, :12].any())
        self.assertEqual(tail, [1])

    def test_random_waits(self):
        rng = random.Random(102)
        output = list(analyze("30S", records([rng.randrange(10) for _ in range(2500)])))
        self.assertTrue(output[-1].startswith("WAIT"), output)

    def test_pattern_and_day_boundary(self):
        data = records([1, 2, 6, 8] * 600)
        output = list(analyze("30S", data))
        self.assertTrue(output[-1].startswith("SMALL"), output)
        self.assertIn("20261230100052401", output[-1])
        self.assertTrue(list(analyze("30S", records([1, 2, 6, 8] * 720)))[-1].startswith("WAIT"))

    def test_alignment(self):
        rooms = {"30S": records([0, 1, 8, 2]), "1M": {"20261230100010002": 2}}
        self.assertIn("pairs=1", list(correlations(rooms))[-1])
        rooms = {"30S": records([0, 1, 8, 7] * 50),
                 "1M": {f"2026123010001{i:04}": 1 if i % 2 else 7 for i in range(1, 101)}}
        self.assertIn("phi=+1.000", list(correlations(rooms))[-1])

    def test_forward_lookup(self):
        bundle = {}
        data = records([1, 2, 6, 8] * 600)
        output = list(analyze("30S", data, forward=bundle))
        self.assertTrue(bundle["approved"])
        self.assertIn("Failed checks: none", output)
        self.assertTrue(output[-1].startswith("SMALL"))
        self.assertEqual(len(bundle["probabilities"]), 3)
        for values in bundle["probabilities"].values():
            self.assertEqual(len(values), 4096)
            self.assertLess(values[int("001100110011", 2)], .45)
            self.assertGreater(values[int("110011001100", 2)], .55)
        empty = {}
        list(analyze("1M", {}, forward=empty))
        self.assertEqual(empty, {})

    def test_forward_rejection(self):
        rng = random.Random(102)
        bundle = {}
        lines = list(analyze("30S", records([rng.randrange(10) for _ in range(2500)]),
                             forward=bundle))
        self.assertFalse(bundle["approved"])
        self.assertTrue(lines[-1].startswith("WAIT"))
        self.assertTrue(any(line.startswith("Failed checks: ") for line in lines)
                        or lines[-1] == "WAIT | No qualifying test forecasts")


if __name__ == "__main__":
    unittest.main()
