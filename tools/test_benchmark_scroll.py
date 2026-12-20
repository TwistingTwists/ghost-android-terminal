"""Synthetic gfxinfo samples for the scroll benchmark. No device required."""
import runpy
import unittest
from argparse import Namespace
from pathlib import Path
from unittest.mock import patch

benchmark = runpy.run_path(str(Path(__file__).with_name("benchmark-scroll")))
drag_frames = benchmark["drag_frames"]
summarize = benchmark["summarize"]
endurance = benchmark["endurance"]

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


class EnduranceTest(unittest.TestCase):
    def setUp(self):
        self.args = Namespace(swipe=[1, 2, 3, 4], endurance=5, durations=[300, 750], sample_every=3, screenshots=None)
        self.pairs = []
        self.pid = "42"
        self.focused = True
        self.ime = "mInputShown=false"
        self.elapsed = 0

    @staticmethod
    def stat(t):
        # Fields 16/17 are child CPU and must be excluded. The name includes a ')'.
        return f"42 (name ) here) S 1 2 3 4 5 6 7 8 9 10 {5+t} {9+t} 100 200 0 0 4 0 123 0"

    def shell(self, command, **kwargs):
        if command.startswith("pidof"):
            return self.pid
        if command == "getconf CLK_TCK":
            return "100"
        if command.startswith("dumpsys window"):
            return "dev.local.ghostterm/.Activity" if self.focused else "other/.Activity"
        if command.startswith("dumpsys input_method | grep -oE"):
            return self.ime
        if command.startswith("dumpsys meminfo"):
            return (f"   TOTAL PSS:   40000  TOTAL RSS:  54000\nStats since: 987654321ns\n"
                    f"Total frames rendered: {1000 + self.elapsed * 50}\nJanky frames: {12 + self.elapsed}\n"
                    "Janky frames (legacy): 999")
        if command == "cat /proc/42/stat":
            return self.stat(self.elapsed)
        if command.startswith("input swipe"):
            self.pairs.append(command)
            self.elapsed += 2
            return ""
        self.fail(command)

    def run_benchmark(self):
        with patch.dict(endurance.__globals__, shell=self.shell), \
                patch("time.monotonic", lambda: self.elapsed), patch("builtins.print"):
            return endurance(self.args)

    def test_immediate_pairs_cycle_and_sample_after_last_complete_pair(self):
        result = self.run_benchmark()
        self.assertEqual(self.pairs, [f"input swipe 1 2 3 4 {ms} && input swipe 3 4 1 2 {ms}"
                                      for ms in (300, 750, 300)])
        self.assertEqual([s["wall_s"] for s in result["samples"]], [0, 4, 6])
        self.assertEqual(result["samples"][0]["pss_kib"], 40000)
        self.assertEqual(result["summary"], dict(pairs=3, wall_s=6, cpu_ms=120, frames=300,
                                                 janky=6, janky_percent=2))

    def test_interruption_stops_before_more_swipes(self):
        self.focused = False
        with self.assertRaisesRegex(RuntimeError, "Open an idle"):
            self.run_benchmark()
        self.assertEqual(self.pairs, [])

    def test_visible_or_unknown_keyboard_prevents_both_modes_from_swiping(self):
        for self.ime in ("mInputShown=true", "", "mInputShown=false\nmInputShown=true"):
            with self.subTest(ime=self.ime), patch.dict(endurance.__globals__, shell=self.shell):
                with self.assertRaisesRegex(RuntimeError, "keyboard"):
                    benchmark["swipe"](self.args.swipe, 750)
                with self.assertRaisesRegex(RuntimeError, "keyboard"):
                    self.run_benchmark()
                self.assertEqual(self.pairs, [])

    def test_process_change_between_samples_stops_before_next_pair(self):
        shell = self.shell

        def restart_after_swipe(command, **kwargs):
            result = shell(command, **kwargs)
            if self.pairs:
                self.pid = "43"
            return result

        with patch.object(self, "shell", restart_after_swipe), self.assertRaisesRegex(RuntimeError, "PID changed"):
            self.run_benchmark()
        self.assertEqual(len(self.pairs), 1)

    def test_reused_pid_and_reset_counters_do_not_produce_deltas(self):
        before = self.run_benchmark()["samples"][0]
        for key in ("start_ticks", "gfx_since_ns", "user_ticks", "system_ticks", "frames", "janky"):
            with self.subTest(key=key), self.assertRaises(RuntimeError):
                benchmark["validate_interval"](before, {**before, key: before[key] - 1})

    def test_unsupported_process_or_graphics_dump_fails(self):
        for malformed in ("", "42 (truncated) S 1", self.stat(0).replace("42 (", "52 (")):
            with self.assertRaises(ValueError):
                benchmark["process_ticks"](malformed, 42)
        with self.assertRaises(ValueError):
            benchmark["device_counters"]("TOTAL PSS: 10\nJanky frames (legacy): 42")


if __name__ == "__main__":
    unittest.main()
