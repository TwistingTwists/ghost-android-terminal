"""Every native VT mutation stamps a new generation. No device required.

HistoryMotion and HistoryNative.move reuse rows between frames with the same generation. A call
that changes cells or selection without stamping would let stale rows reappear, so bridge.cpp
routes each mutation through one helper, and this test fails when a mutating Ghostty call appears
anywhere else in app/src/main/cpp. tools/diag probes are exempt. Viewport-only scrolling is
deliberately unstamped and is not listed.
"""
import re
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
SOURCES = ROOT / "app" / "src" / "main" / "cpp"

STAMP = re.compile(r"\bengine\.generation\s*=\s*next_generation\(\)")

# Call pattern -> the helpers allowed to contain it. An empty set means no helper exists yet:
# add one that stamps the generation, then register it here.
RULES = {
    r"\bghostty_terminal_vt_write\s*\(": {"write_vt"},
    r"\bghostty_terminal_resize\s*\(": {"apply_size"},
    r"\bghostty_terminal_reset\s*\(": set(),
    r"\bghostty_terminal_mode_set\s*\(": set(),
    r"\bghostty_terminal_set\s*\([^;]*\bGHOSTTY_TERMINAL_OPT_SELECTION\b": {"set_selection"},
    r"\bghostty_terminal_set\s*\([^;]*\bGHOSTTY_TERMINAL_OPT_COLOR_(?!SCHEME\b)\w+": {"set_theme"},
    r"\bghostty_tracked_grid_ref_set\s*\(": {"follow"},
    r"\bghostty_terminal_grid_ref_track\s*\(": {"follow"},
}

# Helpers whose body must stamp a new generation before the frame can be reused.
STAMPING = {"write_vt", "apply_size", "set_selection", "set_theme"}

CONTROL = {"if", "for", "while", "switch", "catch", "return", "sizeof"}


def strip(source):
    """Blank comments and literals, keeping offsets so line numbers stay true."""
    pattern = re.compile(r"//[^\n]*|/\*.*?\*/|\"(?:\\.|[^\"\\\n])*\"|'(?:\\.|[^'\\\n])*'", re.S)
    return pattern.sub(lambda m: re.sub(r"[^\n]", " ", m.group(0)), source)


def function_name(header):
    """The function a `{` opens, or None for a type, a control block or an initializer."""
    header = re.sub(r"\s*(const|noexcept|override)\s*$", "", header.strip())
    header = re.sub(r"\)\s*:\s*[^()]*\([^{]*$", ")", header)  # constructor initializer list
    if not header.endswith(")"):
        return None
    depth = 0
    for index in range(len(header) - 1, -1, -1):
        depth += {")": 1, "(": -1}.get(header[index], 0)
        if depth == 0:
            before = header[:index].rstrip()
            break
    else:
        return None
    if before.endswith(")"):  # JNI(name)(...) macros
        inner = re.search(r"\((\w+)\)$", before)
        return inner.group(1) if inner else None
    name = re.search(r"(\w+)$", before)
    if not name or name.group(1) in CONTROL:
        return None
    return name.group(1)


def functions(source):
    """Yield (name, start, end) for every function body, nested ones included."""
    stack = []
    header_start = 0
    for index, char in enumerate(source):
        if char == "{":
            stack.append((function_name(source[header_start:index]), index))
            header_start = index + 1
        elif char == "}":
            if stack:
                name, start = stack.pop()
                if name:
                    yield name, start, index
            header_start = index + 1
        elif char == ";":
            header_start = index + 1


def enclosing(spans, offset):
    inside = [(start, name) for name, start, end in spans if start < offset < end]
    return max(inside)[1] if inside else None


def violations(source, path="source"):
    clean = strip(source)
    spans = list(functions(clean))
    found = []
    for pattern, helpers in RULES.items():
        for match in re.finditer(pattern, clean):
            owner = enclosing(spans, match.start())
            if owner not in helpers:
                line = clean.count("\n", 0, match.start()) + 1
                call = match.group(0).split("(")[0]
                allowed = ", ".join(sorted(helpers)) or "a stamping helper registered here"
                found.append(f"{path}:{line}: {call} in {owner or 'file scope'}, route it through {allowed}")
    return found


def unstamped(source):
    clean = strip(source)
    bodies = {name: clean[start:end] for name, start, end in functions(clean) if name in STAMPING}
    return sorted(name for name in STAMPING if name not in bodies or not STAMP.search(bodies[name]))


class NativeGenerationTest(unittest.TestCase):
    def test_mutations_only_happen_inside_their_helpers(self):
        files = sorted(p for p in SOURCES.iterdir() if p.suffix in (".cpp", ".h"))
        self.assertTrue(any(p.name == "bridge.cpp" for p in files))
        found = []
        for path in files:
            found += violations(path.read_text(), str(path.relative_to(ROOT)))
        self.assertEqual([], found)

    def test_every_helper_stamps_a_new_generation(self):
        self.assertEqual([], unstamped((SOURCES / "bridge.cpp").read_text()))

    def test_checker_reports_calls_outside_helpers_and_ignores_comments(self):
        source = """
            static void write_vt(Engine& engine, const uint8_t* data, size_t length) {
                engine.generation = next_generation();
                ghostty_terminal_vt_write(engine.terminal, data, length);
            }
            // ghostty_terminal_vt_write(engine.terminal, ...) in a comment is fine.
            extern "C" JNIEXPORT void JNICALL JNI(feed)(JNIEnv*, jobject, jlong handle) {
                if (handle) {
                    ghostty_terminal_vt_write(engine.terminal, data, 1);
                }
                ghostty_terminal_set(engine.terminal, GHOSTTY_TERMINAL_OPT_SELECTION, nullptr);
                ghostty_terminal_set(engine.terminal, GHOSTTY_TERMINAL_OPT_DEFAULT_CURSOR_BLINK, &on);
                ghostty_terminal_reset(engine.terminal);
            }
            class Anchor {
                void follow(GhosttyTerminal terminal) {
                    ghostty_tracked_grid_ref_set(ref, terminal, newest);
                }
            };
        """
        found = violations(source)
        self.assertEqual(3, len(found), found)
        self.assertTrue(all(" in feed," in line for line in found), found)
        self.assertEqual(["apply_size", "set_selection", "set_theme"], unstamped(source))


if __name__ == "__main__":
    unittest.main()
