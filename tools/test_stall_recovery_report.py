"""Synthetic paired-device captures for the stall-recovery report. No device required."""
import runpy
import unittest
from pathlib import Path

report = runpy.run_path(str(Path(__file__).with_name("stall-recovery-report.py")))
parse_capture = report["parse_capture"]
summarize = report["summarize"]
format_table = report["format_table"]
median = report["median"]

HEADER = "Ghost Link · Outages 1 · Retries scheduled 2"
CAPTURE = f"""# Wi-Fi to cellular, adaptive recovery off.
scenario: wifi-to-cellular
variant: 0.30.4

disruption-to-echo-ms: 1480
{HEADER}
Input to next output (approx, n=2) p50=12ms p95=18ms max=24ms
+0ms Started · Wifi
+1200ms Network Cellular
+3000ms PingSent rtt=unknown deadline=6000ms
+9000ms PathSlow
+10200ms PathStalled
+10400ms PathCoalesced
+10900ms PathCleared
+10900ms InboundResumed
+14500ms Interrupted · Timeout
+15000ms Retry scheduled after 1000ms

disruption-to-echo-ms: 960
Ghost Link · Outages 0 · Retries scheduled 0
Input to echo (n=1) p50=10ms p95=10ms max=10ms
During transfer, input to echo (n=1) p50=20ms p95=20ms max=20ms
+6000ms PingSent rtt=42ms deadline=3000ms
+9000ms PathStalled
1 older events omitted
"""

CONTROL = """scenario: idle-control
variant: 0.30.5-on
control: yes

disruption-to-echo-ms: 240
Ghost Link · Outages 0 · Retries scheduled 0
+0ms Started · Wifi
+6000ms PingSent rtt=20ms deadline=3000ms
+9000ms PathSlow
"""

BENCHMARK = """scenario: slow-healthy-link
variant: 0.30.5-on
control: yes

echo-benchmark: I/LinkTest: GhostLink n=40 p50=12000us p95=18000us max=24000us
echo-benchmark: GhostLink first echo 4700000 us
echo-benchmark: AlpineSSH n=40 p50=9500us p95=15000us max=19000us first echo 4710000 us
"""


class ParseTest(unittest.TestCase):
    def test_parses_metadata_trials_report_counts_and_omissions(self):
        capture = parse_capture(CAPTURE, "wifi.txt")
        self.assertEqual((capture["scenario"], capture["variant"], capture["control"]),
                         ("wifi-to-cellular", "0.30.4", False))
        self.assertEqual([t["disruption_to_echo_ms"] for t in capture["trials"]], [1480, 960])
        first = capture["trials"][0]["report"]
        self.assertEqual(first, {
            "outages": 1, "retries_scheduled": 2, "refreshes": 1, "coalesced": 1,
            "slow_warnings": 1, "omitted": False,
        })
        second = capture["trials"][1]["report"]
        self.assertEqual(second["outages"], 0)
        self.assertEqual(second["retries_scheduled"], 0)
        self.assertTrue(second["omitted"])

    def test_echo_benchmark_lines_parse_with_and_without_logcat_prefix(self):
        capture = parse_capture(BENCHMARK)
        benchmarks = [trial["echo_benchmark"] for trial in capture["trials"]]
        self.assertEqual(benchmarks[0], {
            "label": "GhostLink", "n": 40, "p50_us": 12000, "p95_us": 18000,
            "max_us": 24000, "first_echo_us": None,
        })
        self.assertEqual(benchmarks[1]["first_echo_us"], 4700000)
        self.assertEqual(benchmarks[2]["label"], "AlpineSSH")
        self.assertTrue(all(trial["report"] is None for trial in capture["trials"]))

    def test_malformed_or_incomplete_captures_fail(self):
        cases = {
            "missing metadata": "disruption-to-echo-ms: 10\nGhost Link · Outages 0 · Retries scheduled 0\n",
            "missing variant": "scenario: wifi-to-cellular\ncontrol: no\n",
            "no trials": "scenario: wifi-to-cellular\nvariant: 0.30.4\n",
            "metadata after trial": (
                "scenario: wifi-to-cellular\nvariant: 0.30.4\ncontrol: no\n"
                "disruption-to-echo-ms: 10\nGhost Link · Outages 0 · Retries scheduled 0\n"
                "control: yes\n"),
            "negative timing": (
                "scenario: wifi-to-cellular\nvariant: 0.30.4\n"
                "disruption-to-echo-ms: -1\nGhost Link · Outages 0 · Retries scheduled 0\n"),
            "bad control": "scenario: idle-control\nvariant: 0.30.4\ncontrol: maybe\n",
            "unknown key": "scenario: wifi-to-cellular\nvariant: 0.30.4\ntrials: 2\n",
            "unknown scenario characters": "scenario: wifi to cellular\nvariant: 0.30.4\n",
            "missing report": "scenario: wifi-to-cellular\nvariant: 0.30.4\ndisruption-to-echo-ms: 10\n",
            "bad report header": (
                "scenario: wifi-to-cellular\nvariant: 0.30.4\ndisruption-to-echo-ms: 10\n"
                "Outages 0\n"),
            "unknown report line": (
                "scenario: wifi-to-cellular\nvariant: 0.30.4\ndisruption-to-echo-ms: 10\n"
                "Ghost Link · Outages 0 · Retries scheduled 0\nnot a report line\n"),
            "bad benchmark": (
                "scenario: slow-healthy-link\nvariant: 0.30.5\necho-benchmark: 12000us\n"),
        }
        for label, text in cases.items():
            with self.subTest(label=label), self.assertRaises(ValueError):
                parse_capture(text)


class SummaryTest(unittest.TestCase):
    def test_groups_by_scenario_and_variant_and_sums_decision_metrics(self):
        other = """scenario: wifi-to-cellular
variant: 0.30.4

disruption-to-echo-ms: 1220
Ghost Link · Outages 2 · Retries scheduled 3
+3000ms PathStalled
+9000ms PathStalled
"""
        summary = summarize([
            parse_capture(CAPTURE, "a.txt"),
            parse_capture(other, "b.txt"),
            parse_capture(CONTROL, "c.txt"),
            parse_capture(BENCHMARK, "d.txt"),
        ])
        self.assertEqual(list(summary), [
            "idle-control / 0.30.5-on",
            "slow-healthy-link / 0.30.5-on",
            "wifi-to-cellular / 0.30.4",
        ])
        wifi = summary["wifi-to-cellular / 0.30.4"]
        self.assertEqual(wifi["trials"], 3)
        self.assertEqual(wifi["reports"], 3)
        self.assertEqual(wifi["disruption_to_echo_ms"], {"trials": 3, "median": 1220, "worst": 1480})
        self.assertEqual(wifi["reconnects"], 3)
        self.assertEqual(wifi["retries_scheduled"], 5)
        self.assertEqual(wifi["refreshes"], 4)
        self.assertEqual(wifi["coalesced"], 1)
        self.assertEqual(wifi["slow_warnings"], 1)
        self.assertEqual(wifi["false_refreshes"], 0)
        self.assertEqual(wifi["trials_with_reconnects"], 2)
        self.assertEqual(wifi["trials_with_omitted_events"], 1)
        self.assertEqual(wifi["echo_benchmark"], None)

        idle = summary["idle-control / 0.30.5-on"]
        self.assertTrue(idle["control"])
        self.assertEqual(idle["false_refreshes"], 0)
        self.assertEqual(idle["reconnects"], 0)

        slow = summary["slow-healthy-link / 0.30.5-on"]
        self.assertIsNone(slow["disruption_to_echo_ms"])
        self.assertIsNone(slow["reconnects"])
        self.assertIsNone(slow["refreshes"])
        self.assertIsNone(slow["false_refreshes"])
        self.assertEqual(slow["echo_benchmark"], {
            "trials": 2, "p50_median_ms": 10.75, "p95_median_ms": 16.5, "max_worst_ms": 24,
        })

    def test_false_refreshes_count_only_on_control_scenarios(self):
        control = CONTROL.replace("+9000ms PathSlow", "+9000ms PathStalled\n+9100ms PathStalled")
        summary = summarize([parse_capture(control)])
        idle = summary["idle-control / 0.30.5-on"]
        self.assertEqual(idle["refreshes"], 2)
        self.assertEqual(idle["false_refreshes"], 2)

    def test_merges_repeated_captures_and_rejects_conflicting_control_flag(self):
        first = parse_capture("scenario: relay-only\nvariant: 0.30.5\ndisruption-to-echo-ms: 500\n"
                              "Ghost Link · Outages 0 · Retries scheduled 0\n")
        second = parse_capture("scenario: relay-only\nvariant: 0.30.5\ndisruption-to-echo-ms: 900\n"
                               "Ghost Link · Outages 0 · Retries scheduled 0\n")
        merged = summarize([first, second])["relay-only / 0.30.5"]
        self.assertEqual(merged["trials"], 2)
        self.assertEqual(merged["disruption_to_echo_ms"], {"trials": 2, "median": 700, "worst": 900})
        conflict = parse_capture("scenario: relay-only\nvariant: 0.30.5\ncontrol: yes\n"
                                 "disruption-to-echo-ms: 100\n"
                                 "Ghost Link · Outages 0 · Retries scheduled 0\n")
        with self.assertRaises(ValueError):
            summarize([first, conflict])

    def test_median_and_table_are_deterministic(self):
        self.assertEqual(median([3, 1, 2]), 2)
        self.assertEqual(median([1, 2]), 1.5)
        self.assertEqual(median([1, 3]), 2)
        table = format_table(summarize([parse_capture(CAPTURE), parse_capture(CONTROL)]))
        lines = table.splitlines()
        self.assertEqual(lines[0].split(), [
            "scenario", "variant", "control", "trials", "reports",
            "echo_median_ms", "echo_worst_ms", "reconnects", "refreshes", "false_refreshes",
        ])
        self.assertIn("idle-control", lines[1])
        self.assertIn("wifi-to-cellular", lines[2])
        self.assertIn("1480", lines[2])


if __name__ == "__main__":
    unittest.main()
