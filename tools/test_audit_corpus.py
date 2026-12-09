#!/usr/bin/env python3
"""Regression tests for tools/audit-corpus on synthetic exports (no device, no real speech).

Run: python3 tools/test_audit_corpus.py
"""
import contextlib
import importlib.machinery
import importlib.util
import io
import json
import struct
import sys
import tempfile
import unittest
import warnings
import zipfile
from pathlib import Path

SCRIPT = Path(__file__).with_name("audit-corpus")
loader = importlib.machinery.SourceFileLoader("audit_corpus", str(SCRIPT))
spec = importlib.util.spec_from_loader("audit_corpus", loader)
audit_corpus = importlib.util.module_from_spec(spec)
sys.modules["audit_corpus"] = audit_corpus
loader.exec_module(audit_corpus)


def wav(sample_rate=16000, milliseconds=500, channels=1, bits=16, format_code=1, payload_bytes=None):
    """The same 44-byte RIFF header DictationStore.putWav writes, with adjustable defects."""
    payload = payload_bytes if payload_bytes is not None else b"\x00\x01" * (sample_rate * milliseconds // 1000)
    header = io.BytesIO()
    header.write(b"RIFF")
    header.write(struct.pack("<I", 36 + len(payload)))
    header.write(b"WAVE")
    header.write(b"fmt ")
    header.write(struct.pack("<IHHIIHH", 16, format_code, channels, sample_rate,
                             sample_rate * channels * bits // 8, channels * bits // 8, bits))
    header.write(b"data")
    header.write(struct.pack("<I", len(payload)))
    return header.getvalue() + payload


def row(recording_id, action="insert", heard="git log", draft="git log", inserted="git log",
        recorded_at_ms=1_766_000_000_000, audio_file=None, audio_sample_rate=None, audio_ms=None):
    return {
        "schema_version": 2,
        "recording_id": recording_id,
        "recorded_at_ms": recorded_at_ms,
        "action": action,
        "heard": heard,
        "draft": draft,
        "inserted": inserted,
        "audio_file": audio_file,
        "audio_sample_rate": audio_sample_rate,
        "audio_ms": audio_ms,
    }


class Export:
    """Builds an export zip the way the app does, with knobs for each defect under test."""

    def __init__(self):
        self.rows = []
        self.members = []
        self.manifest = None
        self.duplicate_member = None

    def add(self, manifest_row, wav_bytes=None, member=None):
        self.rows.append(manifest_row)
        if wav_bytes is not None:
            self.members.append((member or manifest_row["audio_file"], wav_bytes))
        return self

    def write(self, path):
        manifest = self.manifest
        if manifest is None:
            manifest = "".join(json.dumps(item) + "\n" for item in self.rows)
        with zipfile.ZipFile(path, "w") as archive:
            for name, data in self.members:
                archive.writestr(name, data)
            archive.writestr(audit_corpus.MANIFEST, manifest)
            if self.duplicate_member:
                with warnings.catch_warnings():
                    warnings.simplefilter("ignore", UserWarning)
                    archive.writestr(self.duplicate_member[0], self.duplicate_member[1])
        return path


class AuditTest(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.count = 0

    def run_audit(self, export, *extra):
        self.count += 1
        path = export.write(Path(self.directory.name) / f"export{self.count}.zip")
        args = main_args(path, extra)
        result, report = audit_corpus.audit(path, args)
        self.assertIsNotNone(result, report.defects)
        return result, args

    def test_clean_export_has_no_defects(self):
        export = Export()
        export.add(row("a", audio_file="a.wav", audio_sample_rate=16000, audio_ms=500), wav())
        export.add(row("b", heard="get status", draft="get status", inserted="git log",
                       audio_file="b.wav", audio_sample_rate=16000, audio_ms=500), wav())
        export.add(row("c", action="discard", heard="list files", inserted=None,
                       audio_file="c.wav", audio_sample_rate=16000, audio_ms=500), wav())
        export.add(row("d", action="discard", heard="", draft="", inserted=None))
        result, _ = self.run_audit(export)

        self.assertEqual(result["defects"], [])
        self.assertEqual(result["classes"], {"clean accept": 1, "corrected": 1, "rejected": 1,
                                             "no speech": 1, "unknown": 0})
        self.assertEqual(result["audio"]["clean accept"]["valid"], 1)
        self.assertEqual(result["audio"]["no speech"][audit_corpus.NONE], 1)
        self.assertEqual(result["rows"]["recordings"], 4)

    def test_pruned_metadata_is_visible_but_not_a_defect_outside_a_window(self):
        export = Export()
        export.add(row("aged", audio_sample_rate=16000, audio_ms=500,
                       recorded_at_ms=1_700_000_000_000))
        result, _ = self.run_audit(export)
        self.assertEqual(result["defects"], [])
        self.assertEqual(result["audio"]["clean accept"][audit_corpus.METADATA_ONLY], 1)

    def test_pruned_metadata_inside_a_window_is_a_defect(self):
        export = Export()
        old = 1_700_000_000_000
        export.add(row("fresh", audio_sample_rate=16000, audio_ms=500, recorded_at_ms=old))
        path = export.write(Path(self.directory.name) / "export.zip")
        args = main_args(path, ("--since", "2023-11-14T00:00+00:00",
                                 "--until", "2023-11-15T00:00+00:00"))
        result, _ = audit_corpus.audit(path, args)
        self.assertTrue(any("inside the window with no audio" in item for item in result["defects"]))

    def test_missing_member_is_a_defect(self):
        export = Export()
        export.add(row("a", audio_file="a.wav", audio_sample_rate=16000, audio_ms=500))
        result, _ = self.run_audit(export)
        self.assertEqual(result["audio"]["clean accept"]["missing"], 1)
        self.assertTrue(any("not in the export" in item for item in result["defects"]))

    def test_wav_with_empty_manifest_is_a_defect(self):
        export = Export()
        export.members.append(("lost.wav", wav()))
        result, _ = self.run_audit(export)
        self.assertEqual(result["defects"], ["zip member 'lost.wav' is not referenced by any manifest row"])

    def test_duplicate_recording_and_duplicate_member_are_reported(self):
        export = Export()
        export.add(row("a", audio_file="a.wav", audio_sample_rate=16000, audio_ms=500), wav())
        export.add(row("a", action="discard", heard="git log", inserted=None))
        export.duplicate_member = ("a.wav", wav())
        result, _ = self.run_audit(export)
        self.assertIn("a", result["rows"]["overlapping"])
        self.assertTrue(any("appears 2 times" in item for item in result["defects"]))

    def test_repeated_action_for_one_recording_is_a_defect(self):
        export = Export()
        export.add(row("a", audio_file="a.wav", audio_sample_rate=16000, audio_ms=500), wav())
        export.add(row("a", audio_file="a.wav", audio_sample_rate=16000, audio_ms=500))
        result, _ = self.run_audit(export)
        self.assertTrue(any("repeats action 'insert'" in item for item in result["defects"]))

    def test_bad_wavs_are_each_reported(self):
        export = Export()
        export.add(row("stereo", audio_file="stereo.wav", audio_sample_rate=16000, audio_ms=500),
                   wav(channels=2))
        export.add(row("rate", audio_file="rate.wav", audio_sample_rate=16000, audio_ms=500),
                   wav(sample_rate=48000))
        export.add(row("short", audio_file="short.wav", audio_sample_rate=16000, audio_ms=900),
                   wav(milliseconds=100))
        export.add(row("truncated", audio_file="truncated.wav", audio_sample_rate=16000, audio_ms=500),
                   b"RIFF\x00\x00\x00\x00WAVE")
        result, _ = self.run_audit(export)
        self.assertEqual(result["audio"]["clean accept"]["bad"], 4)
        self.assertEqual(result["audio"]["clean accept"]["valid"], 0)
        messages = " ".join(result["defects"])
        self.assertIn("2 channel", messages)
        self.assertIn("48000 Hz", messages)
        self.assertIn("lasts", messages)
        self.assertIn("shorter than a RIFF header", messages)

    def test_fresh_ids_make_completeness_verifiable(self):
        export = Export()
        export.add(row("kept", audio_file="kept.wav", audio_sample_rate=16000, audio_ms=500), wav())
        export.add(row("silent", audio_sample_rate=16000, audio_ms=500))
        result, _ = self.run_audit(export, "--fresh", "kept")
        self.assertEqual(result["defects"], [])
        self.assertEqual(result["completeness"]["missing_fresh"], [])

        result, _ = self.run_audit(export, "--fresh", "kept", "--fresh", "silent", "--fresh", "absent")
        messages = " ".join(result["defects"])
        self.assertIn("fresh recording silent has no audio", messages)
        self.assertIn("fresh recording absent is not in the export", messages)

    def test_fresh_ids_file_is_read(self):
        export = Export()
        export.add(row("kept", audio_file="kept.wav", audio_sample_rate=16000, audio_ms=500), wav())
        ids = Path(self.directory.name) / "fresh.txt"
        ids.write_text("# captured today\nkept\nmissing\n")
        result, _ = self.run_audit(export, "--fresh-ids", str(ids))
        self.assertEqual(result["completeness"]["fresh"], ["kept", "missing"])
        self.assertEqual(result["completeness"]["missing_fresh"], ["missing"])

    def test_expected_count_mismatch_is_a_defect(self):
        export = Export()
        export.add(row("a", audio_file="a.wav", audio_sample_rate=16000, audio_ms=500), wav())
        result, _ = self.run_audit(export, "--expect", "2")
        self.assertTrue(any("expected 2 rows, found 1" in item for item in result["defects"]))
        result, _ = self.run_audit(export, "--expect", "1")
        self.assertEqual(result["defects"], [])

    def test_malformed_manifest_line_does_not_hide_the_rest(self):
        export = Export()
        export.add(row("a", audio_file="a.wav", audio_sample_rate=16000, audio_ms=500), wav())
        export.manifest = "{not json}\n" + "".join(json.dumps(item) + "\n" for item in export.rows)
        result, _ = self.run_audit(export)
        self.assertEqual(result["rows"]["total"], 1)
        self.assertTrue(any("not JSON" in item for item in result["defects"]))

    def test_json_output_is_parseable(self):
        export = Export()
        export.add(row("a", audio_file="a.wav", audio_sample_rate=16000, audio_ms=500), wav())
        export.add(row("b", heard="get status", draft="get status", inserted="git log",
                       audio_file="b.wav", audio_sample_rate=16000, audio_ms=500), wav())
        path = export.write(Path(self.directory.name) / "export.zip")
        printed = io.StringIO()
        with contextlib.redirect_stdout(printed):
            self.assertEqual(audit_corpus.main([str(path), "--json"]), 0)
        result = json.loads(printed.getvalue())
        self.assertEqual(result["rows"]["total"], 2)
        pairs = {(item["before"], item["after"]) for item in result["changes"]["edited"]["counts"]}
        self.assertEqual(pairs, {("get", "git"), ("status", "log")})

    def test_exit_codes_follow_defects(self):
        clean = Export()
        clean.add(row("a", audio_file="a.wav", audio_sample_rate=16000, audio_ms=500), wav())
        clean_path = clean.write(Path(self.directory.name) / "clean.zip")
        with contextlib.redirect_stdout(io.StringIO()):
            self.assertEqual(audit_corpus.main([str(clean_path)]), 0)

        broken = Export()
        broken.add(row("a", audio_file="a.wav", audio_sample_rate=16000, audio_ms=500))
        broken_path = broken.write(Path(self.directory.name) / "broken.zip")
        with contextlib.redirect_stdout(io.StringIO()):
            self.assertEqual(audit_corpus.main([str(broken_path)]), 1)

        not_zip = Path(self.directory.name) / "bad.zip"
        not_zip.write_text("nope")
        with contextlib.redirect_stderr(io.StringIO()):
            self.assertEqual(audit_corpus.main([str(not_zip)]), 2)

    def test_unreadable_export_exits_two(self):
        path = Path(self.directory.name) / "not-a-zip.zip"
        path.write_text("nope")
        result, report = audit_corpus.audit(path, main_args(path, ()))
        self.assertIsNone(result)
        self.assertTrue(any("cannot read" in item for item in report.defects))

    def test_legacy_row_without_audio_fields_is_not_a_defect(self):
        export = Export()
        legacy = row("legacy")
        for key in ("audio_file", "audio_sample_rate", "audio_ms"):
            legacy.pop(key)
        export.rows.append(legacy)
        result, _ = self.run_audit(export)
        self.assertEqual(result["defects"], [])
        self.assertEqual(result["audio"]["clean accept"][audit_corpus.NONE], 1)


class TokenizeTest(unittest.TestCase):
    def test_terms_keep_case_and_command_symbols(self):
        self.assertEqual(audit_corpus.terms("Run kubectl --dry-run on /usr/bin/git at GT-9.25."),
                         ["Run", "kubectl", "--dry-run", "on", "/usr/bin/git", "at", "GT-9.25"])

    def test_changes_are_pairs_and_counted_once_per_recording(self):
        changes = audit_corpus.candidate_changes("Run kubectl on claude", "Run kubectl on GhostTerm")
        self.assertEqual(changes, {("claude", "GhostTerm")})
        self.assertEqual(audit_corpus.candidate_changes("same words", "same words"), set())

        rows = [
            audit_corpus.Row("a", 0, "insert", "git status", "git status", "git log", None, None, None, 1),
            audit_corpus.Row("a", 0, "insert", "git status", "git status", "git log", None, None, None, 2),
            audit_corpus.Row("b", 0, "insert", "git status", "git status", "git log", None, None, None, 3),
            audit_corpus.Row("c", 0, "insert", "same", "same", "same", None, None, None, 4),
        ]
        counts, recordings = audit_corpus.recurring(rows, lambda item: item.draft, lambda item: item.inserted)
        self.assertEqual(counts, {("status", "log"): 2})
        self.assertEqual(recordings, 3)


def main_args(path, extra):
    return audit_corpus.parser().parse_args([str(path), *extra])


if __name__ == "__main__":
    unittest.main(verbosity=2)
