#!/usr/bin/env python3
"""Summarize paired-device stall-recovery captures for Ghost Link.

Each capture file holds one scenario and build variant, then any number of
trials. A trial starts with a timing line and is followed by the copied
LinkRecorder report for that trial.

    # comment
    scenario: wifi-to-cellular
    variant: 0.30.5-adaptiveRecovery-off
    control: no

    disruption-to-echo-ms: 1480
    Ghost Link · Outages 0 · Retries scheduled 0
    +1200ms PingSent rtt=unknown deadline=6000ms
    +7200ms PathStalled
    +10200ms PathCleared

A healthy baseline trial may instead start with an EchoBenchmark line copied
from LinkTest output:

    echo-benchmark: GhostLink n=40 p50=12000us p95=18000us max=24000us

Metadata keys (before the first trial): scenario (required), variant
(required), control (yes|no, default no). A trial has exactly one timing line
(disruption-to-echo-ms or echo-benchmark). The LinkRecorder report is optional
for echo-benchmark trials and required for disruption-to-echo trials.

Decision metrics are grouped by scenario and variant: median and worst case
disruption-to-echo time, reconnect count (LinkRecorder Outages), refreshes
(PathStalled events), coalesced refreshes (PathCoalesced events), and false
refreshes (refreshes during a control scenario).
"""
import argparse
import json
import re
import sys
from pathlib import Path

SCENARIO = re.compile(r"^[A-Za-z0-9][A-Za-z0-9_.-]*$")
METADATA = re.compile(r"^(scenario|variant|control):\s*(.*?)\s*$")
DISRUPTION = re.compile(r"^disruption-to-echo-ms:\s*(-?\d+)\s*$")
BENCHMARK_LINE = re.compile(r"^echo-benchmark:\s*(.+)$")
BENCHMARK = re.compile(
    r"\b(GhostLink|AlpineSSH)\s+n=(\d+)\s+p50=(\d+)us\s+p95=(\d+)us\s+max=(\d+)us\b")
FIRST_ECHO = re.compile(r"\b(GhostLink|AlpineSSH)\s+first echo\s+(\d+)\s+us\b")
REPORT_HEADER = re.compile(r"^Ghost Link · Outages (\d+) · Retries scheduled (\d+)$")
EVENT = re.compile(r"^\+(\d+)ms (\S.*)$")
OMITTED = re.compile(r"^(\d+) older events omitted$")
# 0.30.5 prints "Input to echo (n=...)"; 0.30.4 printed "Input to next output (approx, n=...)".
REPORT_SUMMARY = re.compile(
    r"^(?:During transfer, input to |Input to )"
    r"(?:echo \(n=\d+\)|next output \(approx, n=\d+\)) ")
COUNTED_EVENTS = {
    "PathStalled": "refreshes",
    "PathCoalesced": "coalesced",
    "PathSlow": "slow_warnings",
}


def parse_benchmark(text, where):
    match = BENCHMARK.search(text)
    first = FIRST_ECHO.search(text)
    if not match and not first:
        raise ValueError(
            f"{where}: echo-benchmark needs a LinkTest line like "
            "'GhostLink n=40 p50=12000us p95=18000us max=24000us'")
    if match:
        label, n, p50, p95, worst = match.groups()
        return {
            "label": label,
            "n": int(n),
            "p50_us": int(p50),
            "p95_us": int(p95),
            "max_us": int(worst),
            "first_echo_us": int(first.group(2)) if first else None,
        }
    return {
        "label": first.group(1),
        "n": None,
        "p50_us": None,
        "p95_us": None,
        "max_us": None,
        "first_echo_us": int(first.group(2)),
    }


def parse_report(lines, where):
    if not lines:
        return None
    header = REPORT_HEADER.match(lines[0])
    if not header:
        raise ValueError(
            f"{where}: LinkRecorder report must start with "
            "'Ghost Link · Outages N · Retries scheduled M'")
    outages, retries = (int(value) for value in header.groups())
    report = {
        "outages": outages,
        "retries_scheduled": retries,
        "refreshes": 0,
        "coalesced": 0,
        "slow_warnings": 0,
        "omitted": False,
    }
    for offset, line in enumerate(lines[1:], start=1):
        omitted = OMITTED.match(line)
        if omitted:
            report["omitted"] = int(omitted.group(1)) > 0
            continue
        if REPORT_SUMMARY.match(line):
            continue
        event = EVENT.match(line)
        if not event:
            raise ValueError(f"{where}: unrecognized LinkRecorder line {offset + 1}: {line!r}")
        label = event.group(2).split(None, 1)[0]
        key = COUNTED_EVENTS.get(label)
        if key:
            report[key] += 1
    return report


def parse_capture(text, name="<capture>"):
    lines = text.splitlines()
    scenario = variant = control = None
    trials = []
    current = None

    def finish():
        nonlocal current
        if current is None:
            return
        where = f"{name}: trial at line {current['line']}"
        current["report"] = parse_report(current.pop("report_lines"), where)
        trials.append(current)
        current = None

    for number, raw in enumerate(lines, start=1):
        line = raw.strip()
        if not line or line.startswith("#"):
            continue
        where = f"{name}:{number}"
        if current is None:
            metadata = METADATA.match(line)
            if metadata:
                key, value = metadata.groups()
                if trials:
                    raise ValueError(f"{where}: metadata must appear before the first trial")
                if key == "scenario":
                    if not SCENARIO.match(value):
                        raise ValueError(f"{where}: scenario must be a non-empty word such as wifi-to-cellular")
                    scenario = value
                elif key == "variant":
                    if not value or not SCENARIO.match(value):
                        raise ValueError(f"{where}: variant must be a non-empty word such as 0.30.5-off")
                    variant = value
                else:
                    choice = value.lower()
                    if choice not in ("yes", "no"):
                        raise ValueError(f"{where}: control must be yes or no")
                    control = choice == "yes"
                continue
        if METADATA.match(line):
            raise ValueError(f"{where}: metadata must appear before the first trial")
        disruption = DISRUPTION.match(line)
        if disruption:
            milliseconds = int(disruption.group(1))
            if milliseconds < 0:
                raise ValueError(f"{where}: disruption-to-echo-ms must not be negative")
            if not scenario or not variant:
                raise ValueError(f"{where}: set scenario and variant before the first trial")
            finish()
            current = {
                "line": number,
                "disruption_to_echo_ms": milliseconds,
                "echo_benchmark": None,
                "report_lines": [],
            }
            continue
        benchmark = BENCHMARK_LINE.match(line)
        if benchmark:
            if not scenario or not variant:
                raise ValueError(f"{where}: set scenario and variant before the first trial")
            finish()
            current = {
                "line": number,
                "disruption_to_echo_ms": None,
                "echo_benchmark": parse_benchmark(benchmark.group(1), where),
                "report_lines": [],
            }
            continue
        if current is None:
            if re.match(r"^[A-Za-z][A-Za-z0-9_-]*:", line):
                raise ValueError(f"{where}: unknown key or timing line {line!r}")
            raise ValueError(f"{where}: expected metadata or a trial timing line, got {line!r}")
        current["report_lines"].append(line)
    finish()
    if not scenario or not variant:
        raise ValueError(f"{name}: set scenario and variant")
    if not trials:
        raise ValueError(f"{name}: add at least one trial")
    for trial in trials:
        if trial["disruption_to_echo_ms"] is not None and trial["report"] is None:
            raise ValueError(
                f"{name}: trial at line {trial['line']} needs its LinkRecorder report")
    return {"scenario": scenario, "variant": variant, "control": bool(control), "trials": trials}


def median(values):
    ordered = sorted(values)
    middle = len(ordered) // 2
    if len(ordered) % 2:
        return ordered[middle]
    total = ordered[middle - 1] + ordered[middle]
    return total // 2 if total % 2 == 0 else total / 2


def us_to_ms(microseconds):
    return microseconds // 1000 if microseconds % 1000 == 0 else round(microseconds / 1000, 3)


def summarize(captures):
    groups = {}
    for capture in captures:
        key = (capture["scenario"], capture["variant"])
        group = groups.get(key)
        if group is None:
            group = dict(capture, trials=[])
            groups[key] = group
        elif group["control"] != capture["control"]:
            raise ValueError(
                f"{capture['scenario']} / {capture['variant']}: control conflicts with another capture")
        group["trials"].extend(capture["trials"])

    summary = {}
    for (scenario, variant) in sorted(groups):
        group = groups[(scenario, variant)]
        trials = group["trials"]
        reports = [trial["report"] for trial in trials if trial["report"] is not None]
        timings = [trial["disruption_to_echo_ms"] for trial in trials
                   if trial["disruption_to_echo_ms"] is not None]
        benchmark_trials = [trial["echo_benchmark"] for trial in trials
                            if trial["echo_benchmark"] is not None]
        benchmarks = [entry for entry in benchmark_trials if entry["n"] is not None]

        def total(field):
            return sum(report[field] for report in reports) if reports else None

        refreshes = total("refreshes")
        entry = {
            "scenario": scenario,
            "variant": variant,
            "control": group["control"],
            "trials": len(trials),
            "reports": len(reports),
            "disruption_to_echo_ms": (
                {"trials": len(timings), "median": median(timings), "worst": max(timings)}
                if timings else None),
            "echo_benchmark": (
                {
                    "trials": len(benchmarks),
                    "p50_median_ms": us_to_ms(median([b["p50_us"] for b in benchmarks])),
                    "p95_median_ms": us_to_ms(median([b["p95_us"] for b in benchmarks])),
                    "max_worst_ms": us_to_ms(max(b["max_us"] for b in benchmarks)),
                }
                if benchmarks else None),
            "reconnects": total("outages"),
            "retries_scheduled": total("retries_scheduled"),
            "refreshes": refreshes,
            "coalesced": total("coalesced"),
            "false_refreshes": (refreshes if group["control"] and refreshes is not None else
                                (0 if refreshes is not None else None)),
            "slow_warnings": total("slow_warnings"),
            "trials_with_reconnects": sum(1 for report in reports if report["outages"] > 0),
            "trials_with_omitted_events": sum(1 for report in reports if report["omitted"]),
        }
        summary[f"{scenario} / {variant}"] = entry
    return summary


def format_table(summary):
    columns = ["scenario", "variant", "control", "trials", "reports",
               "echo_median_ms", "echo_worst_ms", "reconnects", "refreshes",
               "false_refreshes"]
    rows = [columns]
    for entry in summary.values():
        echo = entry["disruption_to_echo_ms"]
        rows.append([
            entry["scenario"],
            entry["variant"],
            "yes" if entry["control"] else "no",
            str(entry["trials"]),
            str(entry["reports"]),
            "-" if echo is None else str(echo["median"]),
            "-" if echo is None else str(echo["worst"]),
            "-" if entry["reconnects"] is None else str(entry["reconnects"]),
            "-" if entry["refreshes"] is None else str(entry["refreshes"]),
            "-" if entry["false_refreshes"] is None else str(entry["false_refreshes"]),
        ])
    widths = [max(len(row[index]) for row in rows) for index in range(len(columns))]
    return "\n".join("  ".join(cell.ljust(widths[index]) for index, cell in enumerate(row)).rstrip()
                     for row in rows)


def main():
    parser = argparse.ArgumentParser(
        description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--json", action="store_true", help="print the full grouped summary as JSON")
    parser.add_argument("captures", nargs="+", type=Path)
    args = parser.parse_args()
    parsed = []
    for path in args.captures:
        try:
            parsed.append(parse_capture(path.read_text(encoding="utf-8"), str(path)))
        except (OSError, UnicodeDecodeError, ValueError) as failure:
            parser.error(f"{path}: {failure}")
    try:
        summary = summarize(parsed)
    except ValueError as failure:
        parser.error(str(failure))
    if args.json:
        print(json.dumps(summary, indent=2, ensure_ascii=False))
    else:
        print(format_table(summary))
    return 0


if __name__ == "__main__":
    sys.exit(main())
