// Device probe for experiment 007 slices C and D: the two facts the resync boundary rests on.
//
// It links the exact libghostty-vt in native-deps/ghostty and calls the same header the product
// uses (app/src/main/cpp/vt_scan.h), so neither question is answered by reasoning:
//
//  1. Does CAN/SUB really cancel a half-read sequence in *this* build? The parser state machine
//     says it does; the grid is what decides. Feed `ESC[48;5;`, then either nothing (the measured
//     bug: `Terminated` loses its `T`), or CAN, and print what the screen holds.
//  2. Is the scanner invisible? Run the same byte corpus through two terminals — one with the
//     scanner in the path, one without — and compare the formatted screen byte for byte, in plain
//     text and in VT (which carries the colors and the styles).
//
// Build (arm64 Android, run it through adb on emulator-5556; it is not part of the app):
//   NDK=/private/tmp/android-terminal-toolchain/sdk/ndk/28.2.13676358
//   $NDK/toolchains/llvm/prebuilt/darwin-x86_64/bin/aarch64-linux-android26-clang++ \
//     -std=c++17 -O1 -fno-emulated-tls -static-libstdc++ \
//     -include tools/diag/tls_pad.cpp \
//     -I native-deps/ghostty/include -I app/src/main/cpp \
//     tools/diag/ssh-drop/vt_resync.cpp native-deps/ghostty/arm64-v8a/libghostty-vt.a -o vt_resync
//   adb -s emulator-5556 push vt_resync /data/local/tmp/vt_resync
//   adb -s emulator-5556 shell /data/local/tmp/vt_resync
//
// Every line starts with `ok` or `FAIL`, so the run is one grep.

#include <ghostty/vt.h>
#include <algorithm>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <string>
#include <vector>

#include "vt_scan.h"

static int failures = 0;

static void check(bool passed, const std::string& name, const std::string& detail) {
    std::printf("%s  %-46s %s\n", passed ? "ok  " : "FAIL", name.c_str(), detail.c_str());
    if (!passed) ++failures;
}

static std::string escaped(const std::string& text) {
    std::string out;
    for (unsigned char byte : text) {
        if (byte == '\n') out += "\\n";
        else if (byte == '\r') out += "\\r";
        else if (byte == ' ') out += '.';
        else if (byte < 0x20 || byte == 0x7f) {
            char buffer[8];
            std::snprintf(buffer, sizeof buffer, "\\x%02x", byte);
            out += buffer;
        } else out += static_cast<char>(byte);
    }
    return out;
}

static std::string text_of(GhosttyTerminal terminal, GhosttyFormatterFormat format) {
    GhosttyFormatter formatter = nullptr;
    GhosttyFormatterTerminalOptions options{};
    options.size = sizeof(options);
    options.emit = format;
    options.unwrap = true;
    options.trim = true;
    if (ghostty_formatter_terminal_new(nullptr, &formatter, terminal, options) != GHOSTTY_SUCCESS)
        return "<formatter failed>";
    std::string out;
    for (int attempt = 0; attempt < 4; ++attempt) {
        size_t needed = 0;
        if (ghostty_formatter_format_buf(formatter, nullptr, 0, &needed) == GHOSTTY_SUCCESS || needed == 0) break;
        std::vector<uint8_t> buffer(needed + 1);
        size_t written = 0;
        if (ghostty_formatter_format_buf(formatter, buffer.data(), buffer.size(), &written) == GHOSTTY_SUCCESS) {
            out.assign(reinterpret_cast<char*>(buffer.data()), written);
            break;
        }
    }
    ghostty_formatter_free(formatter);
    return out;
}

static GhosttyTerminal terminal_new() {
    GhosttyTerminal terminal = nullptr;
    GhosttyTerminalOptions options{80, 24, 5000};
    if (ghostty_terminal_new(nullptr, &terminal, options) != GHOSTTY_SUCCESS) return nullptr;
    return terminal;
}

/** Write bytes the way consume() does, optionally through the scanner first. */
static void feed(GhosttyTerminal terminal, const std::string& bytes, vt_scan::Scanner* scanner = nullptr) {
    if (scanner != nullptr) scanner->scan(reinterpret_cast<const uint8_t*>(bytes.data()), bytes.size());
    ghostty_terminal_vt_write(terminal, reinterpret_cast<const uint8_t*>(bytes.data()), bytes.size());
}

/** The last non-empty line of the plain screen. */
static std::string last_line(GhosttyTerminal terminal) {
    std::string text = text_of(terminal, GHOSTTY_FORMATTER_FORMAT_PLAIN);
    while (!text.empty() && (text.back() == '\n' || text.back() == ' ')) text.pop_back();
    const auto start = text.find_last_of('\n');
    return start == std::string::npos ? text : text.substr(start + 1);
}

// --- 1. What the scanner reports ------------------------------------------------------------

static void scanner_corpus() {
    struct Case {
        std::string name;
        std::string bytes;
        uint8_t events;
        vt_scan::State state;
    };
    const std::vector<Case> cases = {
        {"ground text reports nothing", "hello world\r\n", 0, vt_scan::State::Ground},
        {"ED2 is a clear", "\x1b[2J", vt_scan::kClear, vt_scan::State::Ground},
        {"ED3 is a clear", "\x1b[3J", vt_scan::kClear, vt_scan::State::Ground},
        {"ED0 is not a full clear", "\x1b[J", 0, vt_scan::State::Ground},
        {"EL2 is not a full clear", "\x1b[2K", 0, vt_scan::State::Ground},
        {"RIS is a reset", "\x1b" "c", vt_scan::kReset, vt_scan::State::Ground},
        {"DECSTR is a soft reset", "\x1b[!p", vt_scan::kSoftReset, vt_scan::State::Ground},
        {"OSC 133;A is a prompt", "\x1b]133;A\x07", vt_scan::kPrompt, vt_scan::State::Ground},
        {"OSC 133;A with ST is a prompt", "\x1b]133;A\x1b\\", vt_scan::kPrompt, vt_scan::State::Ground},
        {"OSC 133;B is a prompt", "\x1b]133;B\x07", vt_scan::kPrompt, vt_scan::State::Ground},
        {"OSC 0 title is not a prompt", "\x1b]0;hello\x07", 0, vt_scan::State::Ground},
        {"OSC 1330 is not a prompt", "\x1b]1330;x\x07", 0, vt_scan::State::Ground},
        {"half a CSI leaves the parser pending", "\x1b[48;5;", 0, vt_scan::State::Csi},
        {"half an OSC leaves the parser pending", "\x1b]0;unfinished", 0, vt_scan::State::Osc},
        {"half a DCS leaves the parser pending", "\x1bP1;2;3", 0, vt_scan::State::String},
        {"half an escape leaves the parser pending", "\x1b", 0, vt_scan::State::Escape},
        {"CAN returns to ground", "\x1b[48;5;\x18", 0, vt_scan::State::Ground},
        {"SUB returns to ground", "\x1b]0;x\x1a", 0, vt_scan::State::Ground},
        {"a frame after a clear still reports it", "\x1b[H\x1b[2Jrow one\r\n", vt_scan::kClear, vt_scan::State::Ground},
    };
    for (const auto& item : cases) {
        vt_scan::Scanner scanner;
        scanner.scan(reinterpret_cast<const uint8_t*>(item.bytes.data()), item.bytes.size());
        const bool passed = scanner.peek() == item.events && scanner.at() == item.state;
        char detail[96];
        std::snprintf(detail, sizeof detail, "events=%u state=%u pending=%d", scanner.peek(),
                      static_cast<unsigned>(scanner.at()), scanner.pending() ? 1 : 0);
        check(passed, "scan: " + item.name, detail);
    }

    // A pty read can split a sequence anywhere, and consume() hands the scanner one chunk at a
    // time: the state has to carry, exactly as it does in the parser.
    vt_scan::Scanner scanner;
    const std::string bytes = "text\r\n\x1b[2J\x1b[48;5;";
    for (char byte : bytes) scanner.scan(reinterpret_cast<const uint8_t*>(&byte), 1);
    check(scanner.at() == vt_scan::State::Csi, "scan: state carries across one-byte chunks",
          "state=" + std::to_string(static_cast<int>(scanner.at())));

    // ...and the events of a whole stream are the same however it was chopped up.
    vt_scan::Scanner whole;
    whole.scan(reinterpret_cast<const uint8_t*>(bytes.data()), bytes.size());
    const uint8_t expected = whole.take();
    vt_scan::Scanner split;
    for (char byte : bytes) split.scan(reinterpret_cast<const uint8_t*>(&byte), 1);
    check(split.take() == expected && split.at() == whole.at(), "scan: chunking does not change the report",
          "events=" + std::to_string(expected));
}

// --- 2. Does CAN cancel, as far as the grid is concerned? -----------------------------------

static void cancels_pending_sequences() {
    {
        // The measured bug, reproduced: the shell's `Terminated` loses its first letter to the
        // pending CSI, because `T` (0x54) is a valid CSI final byte.
        GhosttyTerminal terminal = terminal_new();
        feed(terminal, "\x1b[48;5;");
        feed(terminal, "Terminated");
        const std::string line = last_line(terminal);
        check(line == "erminated", "grid: without a cancel the T is eaten", escaped(line));
        ghostty_terminal_free(terminal);
    }
    {
        GhosttyTerminal terminal = terminal_new();
        vt_scan::Scanner scanner;
        feed(terminal, "\x1b[48;5;", &scanner);
        const bool pending = scanner.pending();
        feed(terminal, "\x18", &scanner);  // CAN: what resync feeds
        feed(terminal, "Terminated", &scanner);
        const std::string line = last_line(terminal);
        check(pending && !scanner.pending() && line == "Terminated",
              "grid: CAN cancels a pending CSI", escaped(line));
        ghostty_terminal_free(terminal);
    }
    {
        // A string state is the one a naive parser keeps forever: `Terminated` is just content
        // inside the OSC until something terminates it.
        GhosttyTerminal terminal = terminal_new();
        feed(terminal, "\x1b]0;unfinished");
        feed(terminal, "Terminated");
        const std::string swallowed = text_of(terminal, GHOSTTY_FORMATTER_FORMAT_PLAIN);
        check(swallowed.find("erminated") == std::string::npos, "grid: an open OSC eats the next writes",
              escaped(last_line(terminal)));
        ghostty_terminal_free(terminal);

        GhosttyTerminal repaired = terminal_new();
        vt_scan::Scanner scanner;
        feed(repaired, "\x1b]0;unfinished", &scanner);
        feed(repaired, "\x18", &scanner);
        feed(repaired, "Terminated", &scanner);
        const std::string line = last_line(repaired);
        check(line == "Terminated", "grid: CAN cancels a pending OSC", escaped(line));
        ghostty_terminal_free(repaired);
    }
    {
        // Which is why resync sends CAN only while the scanner says a sequence is pending. CAN
        // in the middle of a sequence is consumed by it; CAN in the ground state is a control
        // picture on the grid, so an unconditional cancel would paint two glyphs per reconnect.
        GhosttyTerminal terminal = terminal_new();
        vt_scan::Scanner scanner;
        feed(terminal, "a" "\x18" "b", &scanner);
        const std::string line = last_line(terminal);
        check(line != "ab", "grid: CAN outside a sequence would show", escaped(line));
        ghostty_terminal_free(terminal);
    }
    {
        // DECSTR puts the modes back, and paints nothing: the frame a reconnect holds survives.
        GhosttyTerminal terminal = terminal_new();
        feed(terminal, "frame the boundary keeps\r\n");
        const std::string before = text_of(terminal, GHOSTTY_FORMATTER_FORMAT_PLAIN);
        feed(terminal, "\x1b[!p");
        const std::string after = text_of(terminal, GHOSTTY_FORMATTER_FORMAT_PLAIN);
        check(before == after && before.find("frame the boundary keeps") != std::string::npos,
              "grid: DECSTR leaves the screen alone", escaped(last_line(terminal)));
        ghostty_terminal_free(terminal);
    }
}

// --- 3. The scanner is invisible -----------------------------------------------------------

static void scanner_is_invisible() {
    const std::string corpus =
        "\x1b[?1049h\x1b[2J\x1b[H"
        "\x1b[1;38;5;196mred bold\x1b[0m plain\r\n"
        "\x1b]0;a title\x07\x1b]133;A\x07$ \x1b]133;B\x07"
        "\x1b[48;5;236m\x1b[2K\x1b[1;1Hstatus line\x1b[0m\r\n"
        "unicode: \xe2\x9c\x93 \xe2\x96\x88 \xf0\x9f\x9a\x80\r\n"
        "\x1b[3;5r\x1b[?25l\x1b[4h\x1b[!p"
        "after a soft reset\r\n"
        "\x1b[38;5;";  // ends inside a sequence on purpose: the parser's state is part of the frame

    for (const auto format : {GHOSTTY_FORMATTER_FORMAT_PLAIN, GHOSTTY_FORMATTER_FORMAT_VT}) {
        GhosttyTerminal plain = terminal_new();
        GhosttyTerminal scanned = terminal_new();
        vt_scan::Scanner scanner;
        // Two chunkings, because consume() hands over whatever a read returned.
        feed(plain, corpus.substr(0, 40));
        feed(plain, corpus.substr(40));
        feed(scanned, corpus.substr(0, 40), &scanner);
        feed(scanned, corpus.substr(40), &scanner);
        const std::string want = text_of(plain, format);
        const std::string got = text_of(scanned, format);
        const char* name = format == GHOSTTY_FORMATTER_FORMAT_PLAIN ? "frame: identical plain text" : "frame: identical VT (colors, styles)";
        char detail[96];
        std::snprintf(detail, sizeof detail, "%zuB vs %zuB, %s", want.size(), got.size(),
                      want == got ? "byte for byte" : "DIFFERENT");
        check(want == got && !want.empty(), name, detail);
        if (want != got) {
            std::printf("      want %s\n      got  %s\n", escaped(want).c_str(), escaped(got).c_str());
        }
        ghostty_terminal_free(plain);
        ghostty_terminal_free(scanned);
    }

    // Every milestone the scanner reports is still a byte the terminal saw: the scanner is a
    // second reader of the same buffer, not a shortcut past it.
    {
        GhosttyTerminal terminal = terminal_new();
        vt_scan::Scanner scanner;
        feed(terminal, corpus, &scanner);
        const std::string text = text_of(terminal, GHOSTTY_FORMATTER_FORMAT_PLAIN);
        const bool parsed = text.find("status line") != std::string::npos &&
                            text.find("after a soft reset") != std::string::npos &&
                            text.find("\xe2\x9c\x93") != std::string::npos;
        check(parsed, "frame: the scanned stream still parsed", escaped(last_line(terminal)));
        ghostty_terminal_free(terminal);
    }
}

int main() {
    std::printf("# vt resync probe: the scanner, and what CAN/SUB does to a half-read sequence\n");
    scanner_corpus();
    cancels_pending_sequences();
    scanner_is_invisible();
    std::printf("# %d failure(s)\n", failures);
    return failures == 0 ? 0 : 1;
}
