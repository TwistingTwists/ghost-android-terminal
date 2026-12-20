"""Synthetic atrace data, independent of devices and archived captures."""
import runpy
import unittest
from pathlib import Path

summarize = runpy.run_path(str(Path(__file__).with_name("scroll-trace")))["summarize"]


def mark(us, payload, thread=12):
    return f" local.ghostterm-{thread} (   12) [000] ..... 123.{us:06d}: tracing_mark_write: {payload}\n"


def position(us, value):
    return mark(us, f"C|12|Ghost.scrollPx|{value}")


class ScrollTraceTest(unittest.TestCase):
    def test_first_step_skipped_and_cutoff_inclusive_from_first_position(self):
        lines = [
            mark(700, "C|12|Ghost.rowsPainted|8"),  # Partial draw before the sample.
            mark(800, "B|12|Ghost.draw"),
            mark(900, "C|12|Ghost.rowsPainted|1"),
            position(1000, 140), mark(1100, "E|12"),
            position(21000, 100), position(41000, 100), position(61000, 90),
            position(61001, 0),
        ]
        report = summarize(lines, 100)
        self.assertEqual(report["draws"], 4)
        self.assertEqual(report["step_px"], dict(count=2, min=0, p50=0, max=10, sd=7.07, repeated=1))
        self.assertEqual(report["rows_painted_histogram"], {1: 1})
        self.assertEqual(report["elapsed_us"]["Ghost.draw"]["p95"], 300)

    def test_nested_sections_across_threads_only_count_complete_intervals(self):
        lines = [
            mark(100, "E"), mark(200, "B|12|Ghost.old"), mark(300, "E|12"),
            mark(400, "B|12|Ghost.draw"), mark(500, "B|12|Canvas"),
            mark(600, "B|12|Ghost.history.extract", 13), mark(700, "E"),
            position(800, 90), mark(850, "E|12", 13), mark(900, "E|12"),
            position(10000, 91), position(20000, 92), position(30000, 93),
            mark(31000, "B|12|Ghost.partial"), mark(61000, "E|12"),
        ]
        report = summarize(lines, 100)
        self.assertEqual(report["elapsed_us"], {
            "Ghost.draw": dict(count=1, p50=500, p95=500),
            "Ghost.history.extract": dict(count=1, p50=250, p95=250),
        })
        self.assertEqual(report["step_px"]["min"], -1)

    def test_missing_short_or_truncated_capture_fails(self):
        positions = [position(n * 10000, n) for n in range(4)]
        for lines in ([], ["unrecognized"], positions[:3], positions):
            with self.subTest(lines=lines), self.assertRaises(ValueError):
                summarize(lines, 100)
        with self.assertRaises(ValueError):
            summarize(positions, 40)

    def test_mixed_processes_and_invalid_counters_fail(self):
        for event in ("C|15|Ghost.scrollPx|123", "C|12|Ghost.scrollPx|oops"):
            with self.subTest(event=event), self.assertRaises(ValueError):
                summarize([position(0, 10), mark(10000, event), position(20000, 9),
                           position(30000, 8), position(40000, 7), position(60000, 6)], 100)


if __name__ == "__main__":
    unittest.main()
