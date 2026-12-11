// Diagnostic harness: does libghostty-vt (the exact build in native-deps/ghostty)
// render ANSI escape *parameters* as glyphs when a sequence is split across
// ghostty_terminal_vt_write() calls — i.e. the way bridge.cpp consume() chunks
// pty reads (8 KiB x 16 loop)?
//
// Build (arm64 Android, run on emulator-5556 only):
//   $NDK/toolchains/llvm/prebuilt/darwin-x86_64/bin/aarch64-linux-android26-clang++ \
//     -std=c++17 -O1 -I native-deps/ghostty/include escape_leak.cpp \
//     native-deps/ghostty/arm64-v8a/libghostty-vt.a -o escape_leak
//
// This file is a standalone diagnostic; it does not touch product code.

#include <ghostty/vt.h>
#include <cstdio>
#include <cstring>
#include <string>
#include <vector>

static std::string screen_text(GhosttyTerminal terminal) {
    GhosttyFormatter formatter = nullptr;
    GhosttyFormatterTerminalOptions options{};
    options.size = sizeof(options);
    options.emit = GHOSTTY_FORMATTER_FORMAT_PLAIN;
    options.unwrap = true;
    options.trim = true;
    if (ghostty_formatter_terminal_new(nullptr, &formatter, terminal, options) != GHOSTTY_SUCCESS)
        return "<formatter failed>";
    std::string out;
    for (int attempt = 0; attempt < 4; ++attempt) {
        size_t needed = 0;
        if (ghostty_formatter_format_buf(formatter, nullptr, 0, &needed) == GHOSTTY_SUCCESS || needed == 0) break;
        std::vector<uint8_t> buf(needed + 1);
        size_t written = 0;
        if (ghostty_formatter_format_buf(formatter, buf.data(), buf.size(), &written) == GHOSTTY_SUCCESS) {
            out.assign(reinterpret_cast<char*>(buf.data()), written);
            break;
        }
    }
    ghostty_formatter_free(formatter);
    return out;
}

static std::string escaped(const std::string& text) {
    std::string out;
    for (unsigned char c : text) {
        if (c == '\n') out += "\\n";
        else if (c == '\r') out += "\\r";
        else if (c == ' ') out += '.';
        else if (c < 0x20 || c == 0x7f) { char b[8]; snprintf(b, sizeof b, "\\x%02x", c); out += b; }
        else out += static_cast<char>(c);
    }
    return out;
}

struct Case {
    const char* name;
    std::vector<std::string> chunks;
};

static void run(const Case& test) {
    GhosttyTerminal terminal = nullptr;
    GhosttyTerminalOptions options{80, 24, 5000};
    if (ghostty_terminal_new(nullptr, &terminal, options) != GHOSTTY_SUCCESS) {
        printf("  %-46s TERMINAL CREATE FAILED\n", test.name);
        return;
    }
    for (const auto& chunk : test.chunks)
        ghostty_terminal_vt_write(terminal, reinterpret_cast<const uint8_t*>(chunk.data()), chunk.size());
    auto first = screen_text(terminal);
    // only the first non-empty line matters for these cases
    auto line = first.substr(0, first.find('\n') == std::string::npos ? first.size() : first.find('\n'));
    printf("  %-46s chunks=%zu row0=[%s]\n", test.name, test.chunks.size(), escaped(line).c_str());
    printf("  %-46s                 leaks_params=%s\n", "",
           (line.find("33;") != std::string::npos || line.find(';') != std::string::npos) ? "YES" : "no");
    ghostty_terminal_free(terminal);
}

int main() {
    printf("libghostty-vt build info header: %s\n", "see native-deps/ghostty");
    const std::string whole = "\x1b[33;33mHELLO\x1b[0m";
    std::vector<Case> cases;
    cases.push_back({"single vt_write, one piece", {whole}});
    cases.push_back({"split after ESC[33;", {"\x1b[33;", "33mHELLO\x1b[0m"}});
    cases.push_back({"split after ESC[", {"\x1b[", "33;33mHELLO\x1b[0m"}});
    cases.push_back({"split one byte per vt_write", [] {
                         std::vector<std::string> bytes;
                         const std::string s = "\x1b[33;33mHELLO\x1b[0m";
                         for (char c : s) bytes.emplace_back(1, c);
                         return bytes;
                     }()});
    cases.push_back({"real-world 8 KiB boundary", [] {
                         // 8192 bytes of filler then a CSI split exactly at the read boundary
                         std::string a(8192, 'x');
                         std::string b = "\x1b[0;47;48m";
                         // simulate read() delivering 8192 bytes then the sequence prefix
                         return std::vector<std::string>{a + "\x1b[0;47;", "48m"};
                     }()});
    for (const auto& test : cases) run(test);
    return 0;
}
