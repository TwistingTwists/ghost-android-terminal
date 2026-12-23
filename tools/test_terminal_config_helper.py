#!/usr/bin/env python3
"""Tests for the guest terminal config helper, the skill and the bootstrap hook.

The helper must not parse terminal.toml: `show` and `validate` are only as good
as the answer the app's control API gives. These tests run the shipped script
against a fake ControlServer socket, so they cover the wire format, the exit
codes an agent branches on, and the offline message without a phone.
"""
import json
import os
import shutil
import socket
import subprocess
import sys
import tempfile
import threading
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
HELPER = ROOT / "app/src/main/assets/ghost-terminal-config"
SKILL = ROOT / "app/src/main/assets/terminal-config-skill.md"
BOOTSTRAP = ROOT / "app/src/main/assets/guest-bootstrap.sh"
PREREQUISITES = ROOT / "app/src/main/assets/guest-prerequisites.sh"
MISE = ROOT / "app/src/main/assets/mise-bootstrap.sh"
TOKEN = "0123456789abcdef" * 4
HAS_JQ = shutil.which("jq") is not None

failures = []


def check(condition, message):
    if not condition:
        failures.append(message)


class FakeControl:
    """One JSON request line, one JSON reply, the way ControlServer answers."""

    def __init__(self, reply):
        self.socket = socket.socket()
        self.socket.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        self.socket.bind(("127.0.0.1", 0))
        self.socket.listen(8)
        self.port = self.socket.getsockname()[1]
        self.reply = reply
        self.requests = []
        self.errors = []
        self.thread = threading.Thread(target=self.serve, daemon=True)
        self.thread.start()

    def serve(self):
        while True:
            try:
                connection, _ = self.socket.accept()
            except OSError:
                return
            try:
                with connection:
                    data = b""
                    while b"\n" not in data:
                        chunk = connection.recv(65536)
                        if not chunk:
                            break
                        data += chunk
                    self.requests.append(json.loads(data.split(b"\n", 1)[0].decode()))
                    connection.sendall((json.dumps(self.reply) + "\n").encode())
            except (OSError, ValueError) as failure:
                self.errors.append(str(failure))

    def close(self):
        self.socket.close()


def config_result(problems=None, bar=None, valid=None):
    problems = problems or []
    if valid is None:
        valid = not any(
            (problem.get("severity") or ("error" if problem.get("fatal") else "warning")) == "error"
            for problem in problems
        )
    return {
        "path": "/data/user/0/dev.local.ghostterm/files/config/terminal.toml",
        "text": "version = 1\n",
        "valid": valid,
        "active": {"status": "file", "savedAt": 1765363200000},
        "config": {
            "version": 1,
            "terminal": {"scroll_on_input": "back"},
            "bar": bar or {
                "visible": "always",
                "fullscreen": "follow",
                "reveal_on_tap": True,
                "keys": ["esc", "ctrl", "tab", "interrupt", "arrows"],
                "expanded_row": True,
                "expanded_keys": ["arrows"],
                "pin_modifiers": "auto",
                "labels": {},
                "custom": [],
            },
        },
        "problems": problems,
        "history": [],
    }


def run(home, arguments, environment=None):
    variables = {"HOME": str(home), "PATH": os.environ["PATH"]}
    variables.update(environment or {})
    return subprocess.run(
        [str(HELPER), *arguments],
        capture_output=True,
        text=True,
        env=variables,
        timeout=30,
    )


def helper_path(home):
    return str(home / ".config/ghost-terminal/app/terminal.toml")


def credentials(server, token=TOKEN):
    """The two variables a shell gets by hand: the token Control shows, and the fixed port."""
    variables = {"GHOSTTERM_PORT": str(server.port)}
    if token is not None:
        variables["GHOSTTERM_TOKEN"] = token
    return variables


def test_path_needs_no_app():
    with tempfile.TemporaryDirectory() as directory:
        home = Path(directory)
        result = run(home, ["path"])
        check(result.returncode == 0, f"path exits 0 without the app: {result.returncode}")
        check(result.stdout.strip() == helper_path(home), f"path prints the guest path: {result.stdout!r}")
        check("writes this file" in result.stderr, f"path mentions the missing file: {result.stderr!r}")
        (home / ".config/ghost-terminal/app").mkdir(parents=True)
        (home / ".config/ghost-terminal/app/terminal.toml").write_text("version = 1\n")
        result = run(home, ["path"])
        check(result.returncode == 0 and result.stderr == "", "path is quiet once the file exists")


def test_show_reports_what_the_app_resolved():
    with tempfile.TemporaryDirectory() as directory:
        home = Path(directory)
        control = FakeControl({"ok": True, "result": config_result()})
        try:
            result = run(home, ["show", "--json"], credentials(control))
        finally:
            control.close()
        check(result.returncode == 0, f"show --json exits 0: {result.returncode} {result.stderr!r}")
        try:
            payload = json.loads(result.stdout)
        except ValueError as failure:
            check(False, f"show --json prints one JSON line: {failure} {result.stdout!r}")
            return
        check(payload["ok"] is True, "show --json keeps the API envelope")
        check(payload["result"]["config"]["bar"]["fullscreen"] == "follow", "show --json carries the resolved bar")
        check(control.errors == [], f"the fake server saw no bad request: {control.errors}")
        check(len(control.requests) == 1, f"one request per call: {control.requests}")
        check(control.requests[0] == {"token": TOKEN, "method": "config.get"},
              f"the request is the documented shape: {control.requests}")


def test_show_ignores_the_file_beside_it():
    """A second parser would read this file. The helper must report the app's answer."""
    with tempfile.TemporaryDirectory() as directory:
        home = Path(directory)
        (home / ".config/ghost-terminal/app").mkdir(parents=True)
        (home / ".config/ghost-terminal/app/terminal.toml").write_text(
            'version = 1\n[bar]\nfullscreen = "hidden"\n'
        )
        control = FakeControl({"ok": True, "result": config_result()})
        try:
            result = run(home, ["show"], credentials(control))
        finally:
            control.close()
        check(result.returncode == 0, f"show exits 0: {result.returncode} {result.stderr!r}")
        check("always" in result.stdout, f"show prints the app's visible rule: {result.stdout!r}")
        check('"scroll_on_input"' in result.stdout and '"back"' in result.stdout,
              f"show reports the active scroll mode: {result.stdout!r}")
        check('"hidden"' not in result.stdout, f"show does not parse the local file: {result.stdout!r}")
        check(result.stdout.startswith(f"Path: {helper_path(home)}"), f"show names the guest path: {result.stdout!r}")


def test_validate_exit_codes_and_lines():
    clean = FakeControl({"ok": True, "result": config_result()})
    with tempfile.TemporaryDirectory() as directory:
        home = Path(directory)
        try:
            result = run(home, ["validate", "--json"], credentials(clean))
        finally:
            clean.close()
        check(result.returncode == 0, f"validate exits 0 on a clean file: {result.returncode}")
        check(json.loads(result.stdout)["result"]["problems"] == [], "validate --json carries an empty problem list")
        check(json.loads(result.stdout)["result"]["valid"] is True, "validate --json carries the typed verdict")
        check("text" not in clean.requests[0], f"plain validate sends no candidate text: {clean.requests}")
    if HAS_JQ:
        clean = FakeControl({"ok": True, "result": config_result()})
        with tempfile.TemporaryDirectory() as directory:
            home = Path(directory)
            try:
                result = run(home, ["validate"], credentials(clean))
            finally:
                clean.close()
            check("No problems." in result.stdout, f"validate says so in words: {result.stdout!r}")

    problems = [
        {"line": 3, "message": 'unknown key "colour"', "severity": "warning", "fatal": False},
        {"line": 7, "message": 'expected a string for "visible"', "severity": "error", "fatal": True},
    ]
    warned = FakeControl({"ok": True, "result": config_result(problems)})
    with tempfile.TemporaryDirectory() as directory:
        home = Path(directory)
        try:
            result = run(home, ["validate"], credentials(warned))
        finally:
            warned.close()
        check(result.returncode == 1, f"validate exits 1 on an error: {result.returncode}")
        check("unknown key" in result.stdout and "colour" in result.stdout,
              f"validate prints the warning: {result.stdout!r}")
        check("expected a string for" in result.stdout and "visible" in result.stdout,
              f"validate prints the error: {result.stdout!r}")
        if HAS_JQ:
            check('unknown key "colour"' in result.stdout, f"jq unescapes the warning: {result.stdout!r}")
            check("7: " in result.stdout, f"validate prints the line number: {result.stdout!r}")
            check("1 error(s), 1 warning(s)" in result.stdout, f"validate counts both: {result.stdout!r}")

    warning_result = config_result(problems[:1])
    warning_result["active"] = {"status": "retained"}
    only_warnings = FakeControl({"ok": True, "result": warning_result})
    with tempfile.TemporaryDirectory() as directory:
        home = Path(directory)
        try:
            plain = run(home, ["validate"], credentials(only_warnings))
            check(plain.returncode == 0 and "app is using this file" not in plain.stdout,
                  "a valid file on disk may not be active yet")
            result = run(home, ["validate", "--json"], credentials(only_warnings))
            check(json.loads(result.stdout)["result"]["active"]["status"] == "retained",
                  "validation preserves separate activation metadata")
        finally:
            only_warnings.close()
        check(result.returncode == 0, f"a warning is not an error: {result.returncode}")


def test_validate_a_staged_candidate_before_mv():
    """`validate FILE` sends the bytes to the app; it never replaces or rewrites anything."""
    if not HAS_JQ:
        print("skip: staging a candidate needs jq")
        return
    with tempfile.TemporaryDirectory() as directory:
        home = Path(directory)
        candidate = home / "terminal.toml.candidate"
        text = 'version = 1\n[bar]\nvisible = "sometimes"\n'
        candidate.write_text(text)
        problems = [{"line": 3, "message": '`bar.visible` must be one of "always", "keyboard", "hidden"',
                     "severity": "error", "fatal": True}]

        server = FakeControl({"ok": True, "result": config_result(problems)})
        try:
            result = run(home, ["validate", str(candidate)], credentials(server))
        finally:
            server.close()
        check(result.returncode == 1, f"a rejected candidate exits 1: {result.returncode} {result.stderr!r}")
        check(server.requests and server.requests[0]["method"] == "config.validate",
              f"the staged check asks config.validate: {server.requests}")
        check(server.requests[0].get("text") == text, f"the candidate text is sent whole: {server.requests}")
        check("Candidate:" in result.stdout, f"the output names the candidate: {result.stdout!r}")
        check("would reject" in result.stdout, f"the output says not to move it: {result.stdout!r}")
        check(candidate.read_text() == text, "the helper never rewrites the candidate")
        check(not (home / ".config/ghost-terminal/app/terminal.toml").exists(),
              "the helper never writes terminal.toml")

        server = FakeControl({"ok": True, "result": config_result()})
        try:
            result = run(home, ["validate", "--json", str(candidate)], credentials(server))
        finally:
            server.close()
        check(result.returncode == 0, f"an accepted candidate exits 0: {result.returncode} {result.stderr!r}")
        payload = json.loads(result.stdout)
        check(payload["result"]["valid"] is True, "the staged answer keeps the typed verdict")
        check(server.requests[0].get("text") == text, "the JSON mode stages the same text")


def test_the_offline_messages_are_actionable():
    with tempfile.TemporaryDirectory() as directory:
        home = Path(directory)
        result = run(home, ["validate"])
        check(result.returncode == 3, f"no control exits 3: {result.returncode}")
        check("GHOSTTERM_TOKEN" in result.stderr, f"the message says how to authenticate: {result.stderr!r}")
        check("Control" in result.stderr, f"the message names the Control screen: {result.stderr!r}")

    rejecting = FakeControl({"ok": False, "error": "Unauthorized."})
    with tempfile.TemporaryDirectory() as directory:
        home = Path(directory)
        try:
            result = run(home, ["show"], credentials(rejecting))
        finally:
            rejecting.close()
        check(result.returncode == 3, f"a rejected token exits 3: {result.returncode}")
        check("rejected" in result.stderr, f"the message says the token was rejected: {result.stderr!r}")

    closed = socket.socket()
    closed.bind(("127.0.0.1", 0))
    port = closed.getsockname()[1]
    closed.close()
    with tempfile.TemporaryDirectory() as directory:
        home = Path(directory)
        result = run(home, ["show"], {"GHOSTTERM_PORT": str(port), "GHOSTTERM_TOKEN": TOKEN})
        check(result.returncode == 3, f"a closed port exits 3: {result.returncode}")
        check(str(port) in result.stderr, f"the message names the port: {result.stderr!r}")


def test_usage_errors():
    with tempfile.TemporaryDirectory() as directory:
        home = Path(directory)
        check(run(home, []).returncode == 2, "no subcommand is a usage error")
        check(run(home, ["format"]).returncode == 2, "an unknown subcommand is a usage error")
        check(run(home, ["validate", "one", "two"]).returncode == 2, "two candidate files is a usage error")
        help_result = run(home, ["--help"])
        check(help_result.returncode == 0, "--help exits 0")
        check("ghost-terminal-config validate" in help_result.stdout, f"--help lists validate: {help_result.stdout!r}")


def test_the_token_is_the_only_credential_and_is_never_stored():
    server = FakeControl({"ok": True, "result": config_result()})
    with tempfile.TemporaryDirectory() as directory:
        home = Path(directory)
        try:
            result = run(home, ["show", "--json"], credentials(server))
        finally:
            server.close()
        check(result.returncode == 0, f"an exported token works: {result.returncode} {result.stderr!r}")
        check(server.requests and server.requests[0]["token"] == TOKEN, "the exported token is sent")
        check(not any(p.name == "token" for p in home.rglob("*")), "the helper writes no token anywhere")
    with tempfile.TemporaryDirectory() as directory:
        home = Path(directory)
        result = run(home, ["show"], {"GHOSTTERM_PORT": str(server.port)})
        check(result.returncode == 3, f"a missing token exits 3: {result.returncode}")
        check("GHOSTTERM_TOKEN" in result.stderr, f"a missing token is named: {result.stderr!r}")


def test_the_bash_transport_reaches_the_app():
    """Ubuntu's base image has bash and neither nc nor a package manager hook."""
    if not shutil.which("bash"):
        print("skip: no bash on this machine")
        return
    server = FakeControl({"ok": True, "result": config_result()})
    with tempfile.TemporaryDirectory() as directory:
        home = Path(directory)
        bin_directory = home / "bin"
        bin_directory.mkdir()
        for tool in ("sh", "bash", "head", "tr", "sed", "cat"):
            found = shutil.which(tool)
            if found:
                (bin_directory / tool).symlink_to(found)
        try:
            result = run(home, ["validate", "--json"], {
                **credentials(server),
                "PATH": str(bin_directory),
            })
        finally:
            server.close()
        check(result.returncode == 0, f"bash's /dev/tcp reaches the app: {result.returncode} {result.stderr!r}")
        check(server.requests and server.requests[0]["method"] == "config.validate",
              f"the bash transport sends the method: {server.requests}")


def test_skill_is_discoverable_and_current():
    text = SKILL.read_text()
    check(text.startswith("---\n"), "the skill starts with frontmatter")
    header = text.split("---", 2)[1]
    fields = {}
    for line in header.splitlines():
        if ":" in line and not line.startswith(" "):
            key, value = line.split(":", 1)
            fields[key.strip()] = value.strip()
    check(fields.get("name") == "terminal-config", f"the skill's name is terminal-config: {fields.get('name')!r}")
    description = fields.get("description", "")
    check(0 < len(description) <= 1024, f"the description fits PiG's limit: {len(description)}")
    check("terminal.toml" in description, "the description names the file")
    for expected in ("version = 1", "ghost-terminal-config validate", "expanded_keys", "fullscreen",
                     "reveal_on_tap", "Ubuntu", "validate FILE", "last accepted", "candidate"):
        check(expected in text, f"the skill explains {expected!r}")


def test_the_bootstrap_checks_what_the_app_installs():
    text = BOOTSTRAP.read_text()
    check("ghost-terminal-config" in text, "the bootstrap checks the helper")
    check(".agents/skills/terminal-config/SKILL.md" in text, "the bootstrap checks the skill")
    packages = PREREQUISITES.read_text()
    check("jq" in packages, "the prerequisite step installs jq for readable show and validate")
    check("apk add" in packages and "apt-get install" in packages,
          "the prerequisite step covers both guests")
    mise = MISE.read_text()
    check("linux-arm64-musl" in mise and "linux-arm64.tar.xz" in mise,
          "the mise step picks the archive by libc")
    check("mise exec --" in mise, "the mise step runs a tool through mise")
    for script in (BOOTSTRAP, PREREQUISITES, MISE, HELPER):
        result = subprocess.run(["sh", "-n", str(script)], capture_output=True, text=True)
        check(result.returncode == 0, f"{script.name} parses: {result.stderr}")
    check(os.access(HELPER, os.X_OK), "the helper is committed executable")


def test_normalize_stdin():
    if not HAS_JQ:
        return
    cli = HELPER.with_name("ghost-tools")
    server = FakeControl({"ok": True, "result": {"text": "draft"}})

    def normalize(**kwargs):
        return subprocess.run(
            [str(cli), "run", "dictation.normalize", "--stdin", "--json"],
            env={"PATH": os.environ["PATH"], **credentials(server)},
            capture_output=True, text=True, timeout=15, **kwargs,
        )

    try:
        directory = os.open(ROOT, os.O_RDONLY)
        try:
            result = normalize(stdin=directory)
        finally:
            os.close(directory)
        check(result.returncode == 2 and not result.stdout and "stdin" in result.stderr,
              "an unreadable stdin must fail before contacting Control")
        for text in ("x" * 8193, "x" * 32769, "🐚" * 4096 + "a", "界" * 8193):
            result = normalize(input=text)
            check(result.returncode == 2 and not result.stdout and "8192 UTF-16" in result.stderr
                  and "jq:" not in result.stderr, "oversized drafts consistently fail as usage errors")
        check(not server.requests, "invalid stdin never reaches Control")
        for text in ("", "draft\n\n", "a\0b", "x" * 8192, "🐚" * 4096, "界" * 8192):
            result = normalize(input=text)
            check(result.returncode == 0 and server.requests[-1]["text"] == text,
                  "valid drafts reach Control exactly, including trailing newlines and Unicode")
    finally:
        server.close()


def test_ghost_tools():
    cli = HELPER.with_name("ghost-tools")

    def invoke(*args, server=None, stdin=""):
        env = {"PATH": os.environ["PATH"]}
        if server:
            env.update(credentials(server))
        return subprocess.run([str(cli), *args], input=stdin, capture_output=True, text=True, env=env, timeout=15)

    descriptors = json.loads(invoke("list", "--json").stdout)
    check([d["name"] for d in descriptors] == ["config.validate", "dictation.normalize"], "offline tool catalog")
    for item in descriptors:
        check(json.loads(invoke("describe", item["name"], "--json").stdout) == item, "describe matches list")
    check(invoke("run", "session.send").returncode == 2, "reject unlisted commands")
    check(invoke("run", "dictation.normalize").returncode == 3, "missing token")
    if not HAS_JQ:
        return
    server = FakeControl({"ok": True, "result": {"text": "kubectl $HOME"}})
    try:
        text = 'cube "control"\n$HOME 🐚'
        result = invoke("run", "dictation.normalize", "--stdin", "--json", stdin=text, server=server)
        check(json.loads(result.stdout) == server.reply, "normalization JSON output")
        check(server.requests == [{"method": "dictation.normalize", "token": TOKEN, "text": text}], "exact draft input")
        result = invoke("run", "dictation.normalize", "--text", "--json", server=server)
        check(result.stdout == "kubectl $HOME\n" and server.requests[-1]["text"] == "--json", "literal argument")
        server.reply = {"ok": False, "error": "Grant required"}
        result = invoke("run", "dictation.normalize", server=server)
        check(result.returncode == 3 and not result.stdout and "Grant required" in result.stderr, "denied")
        server.reply = {"ok": True, "result": config_result(valid=False)}
        with tempfile.TemporaryDirectory() as home:
            candidate = Path(home) / "new config.toml"
            candidate.write_text("[")
            result = invoke("run", "config.validate", str(candidate), "--json", server=server)
            check(result.returncode == 1 and not json.loads(result.stdout)["result"]["valid"], "invalid staged TOML")
            check(server.requests[-1]["text"] == "[", "file contents reach the validator")
        server.reply = {"ok": True, "result": config_result()}
        result = invoke("run", "config.validate", server=server)
        check(result.returncode == 0 and "text" not in server.requests[-1], "validate the current file")
    finally:
        server.close()


def main():
    for test in (
        test_normalize_stdin,
        test_ghost_tools,
        test_path_needs_no_app,
        test_show_reports_what_the_app_resolved,
        test_show_ignores_the_file_beside_it,
        test_validate_exit_codes_and_lines,
        test_validate_a_staged_candidate_before_mv,
        test_the_offline_messages_are_actionable,
        test_usage_errors,
        test_the_token_is_the_only_credential_and_is_never_stored,
        test_the_bash_transport_reaches_the_app,
        test_skill_is_discoverable_and_current,
        test_the_bootstrap_checks_what_the_app_installs,
    ):
        before = len(failures)
        try:
            test()
        except Exception as failure:  # noqa: BLE001 - a crashing test is a failing test
            failures.append(f"{test.__name__} raised {failure!r}")
        print(f"{'ok  ' if len(failures) == before else 'FAIL'} {test.__name__}")
    if failures:
        print(f"\n{len(failures)} failure(s):")
        for failure in failures:
            print(f"  - {failure}")
        return 1
    print(f"\nAll guest terminal config checks passed (jq: {'yes' if HAS_JQ else 'no'}).")
    return 0


if __name__ == "__main__":
    sys.exit(main())
