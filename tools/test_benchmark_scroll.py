"""Synthetic gfxinfo samples for the scroll benchmark. No device required."""
import runpy
import unittest
from pathlib import Path

benchmark = runpy.run_path(str(Path(__file__).with_name("benchmark-scroll")))
drag_frames = benchmark["drag_frames"]
summarize = benchmark["summarize"]

HEADER = "Flags,IntendedVsync,HandleInputStart,AnimationStart,SyncQueued,FrameCompleted,FrameDeadline,"
UP = "MotionEvent(deviceId=-1, eventTime=250000000, source=TOUCHSCREEN, action=UP, pressure=0)"
FIRST = "0,150000000,151000000,152000000,156000000,161000000,166000000,"
SECOND = "0,185000000,186000000,188000000,194000000,205000000,201000000,"


class ScrollBenchmarkTest(unittest.TestCase):
    def test_excludes_preceding_frames_and_fling_and_deduplicates_snapshots(self):
        before = "0,140000000,145000000,"
        after = "0,250000000,250000000,"
        dump = "\n".join([HEADER, before, FIRST, UP, HEADER, FIRST, SECOND, after])
        rows = drag_frames(dump, 100)
        self.assertEqual([r["IntendedVsync"] for r in rows], [150000000, 185000000])

    def test_timing_distributions_exclude_gaps_between_drags(self):
        run = drag_frames("\n".join([HEADER, FIRST, SECOND, UP]), 100)
        report = summarize([run, run], 100)
        self.assertEqual(report["fps"], 20)
        self.assertEqual(report["frame_gap_ms"]["p50"], 35)
        self.assertEqual(report["input_elapsed_ms"]["p95"], 2)
        self.assertEqual(report["ui_elapsed_ms"]["p50"], 5)
        self.assertEqual(report["deadline_misses"], 2)

    def test_unsupported_or_empty_capture_fails(self):
        for invalid in (HEADER, UP, "\n".join([HEADER, FIRST, UP])):
            with self.assertRaises(ValueError):
                drag_frames(invalid, 100)


if __name__ == "__main__":
    unittest.main()
