// Device probe for GT-4 scrollback: VT pruning behavior and tracked-ref Anchor invariants.
//
// The product creates terminals with max_scrollback = 5000 (bridge.cpp create). That value is a
// byte budget, so an 80-column VT retains roughly 825-1,150 rows and prunes a whole page at once.
//
// Build (arm64 Android, run through adb; it is not part of the app):
//   NDK=$ANDROID_HOME/ndk/28.2.13676358
//   $NDK/toolchains/llvm/prebuilt/darwin-x86_64/bin/aarch64-linux-android26-clang++ \
//     -std=c++17 -O1 -fno-emulated-tls -static-libstdc++ \
//     -include tools/diag/tls_pad.cpp -I native-deps/ghostty/include \
//     tools/diag/scroll_prune.cpp native-deps/ghostty/arm64-v8a/libghostty-vt.a -o /tmp/scroll_prune
//   adb push /tmp/scroll_prune /data/local/tmp/scroll_prune && adb shell /data/local/tmp/scroll_prune
//
// Every line starts with `ok`, `FAIL` or `info`, so the run is one grep.

#include <ghostty/vt.h>
#include <atomic>
#include <cstdint>
#include <cstdio>
#include <string>

static int failures = 0;
static std::atomic<uint64_t> highest_position{0};

static uint64_t next_epoch() {
    return highest_position.fetch_add(1, std::memory_order_relaxed) + 1;
}

static void publish_position(uint64_t position) {
    auto seen = highest_position.load(std::memory_order_relaxed);
    while (seen < position &&
        !highest_position.compare_exchange_weak(seen, position, std::memory_order_relaxed)) {}
}

static void check(bool passed, const std::string& name, const std::string& detail) {
    std::printf("%s  %-56s %s\n", passed ? "ok  " : "FAIL", name.c_str(), detail.c_str());
    if (!passed) ++failures;
}

static GhosttyTerminalScrollbar bar(GhosttyTerminal terminal) {
    GhosttyTerminalScrollbar out{};
    ghostty_terminal_get(terminal, GHOSTTY_TERMINAL_DATA_SCROLLBAR, &out);
    return out;
}

/** Text of the first viewport row, which `seq`-style output makes a line number. */
static std::string top_row(GhosttyTerminal terminal) {
    std::string out;
    for (uint16_t column = 0; column < 12; ++column) {
        GhosttyGridRef ref{};
        ref.size = sizeof(ref);
        GhosttyPoint point{};
        point.tag = GHOSTTY_POINT_TAG_VIEWPORT;
        point.value.coordinate = {column, 0};
        if (ghostty_terminal_grid_ref(terminal, point, &ref) != GHOSTTY_SUCCESS) break;
        uint32_t codepoints[4];
        size_t length = 0;
        if (ghostty_grid_ref_graphemes(&ref, codepoints, 4, &length) != GHOSTTY_SUCCESS || length == 0) break;
        if (codepoints[0] < 0x80) out += static_cast<char>(codepoints[0]);
    }
    return out;
}

static void write_str(GhosttyTerminal terminal, const std::string& bytes) {
    ghostty_terminal_vt_write(terminal, reinterpret_cast<const uint8_t*>(bytes.data()), bytes.size());
}

static void lines(GhosttyTerminal terminal, int& next, int count) {
    std::string bytes;
    for (int i = 0; i < count; ++i) bytes += std::to_string(next++) + "\r\n";
    write_str(terminal, bytes);
}

static void scroll_delta(GhosttyTerminal terminal, intptr_t delta) {
    GhosttyTerminalScrollViewport scroll{};
    scroll.tag = GHOSTTY_SCROLL_VIEWPORT_DELTA;
    scroll.value.delta = delta;
    ghostty_terminal_scroll_viewport(terminal, scroll);
}

static void scroll_bottom(GhosttyTerminal terminal) {
    GhosttyTerminalScrollViewport bottom{};
    bottom.tag = GHOSTTY_SCROLL_VIEWPORT_BOTTOM;
    ghostty_terminal_scroll_viewport(terminal, bottom);
}

static std::string describe(GhosttyTerminal terminal) {
    const auto b = bar(terminal);
    return "offset=" + std::to_string(b.offset) + " total=" + std::to_string(b.total) +
        " len=" + std::to_string(b.len) + " top=" + top_row(terminal);
}

static GhosttyTerminal new_terminal(uint16_t cols = 80, uint16_t rows = 24) {
    GhosttyTerminal terminal = nullptr;
    GhosttyTerminalOptions options{cols, rows, 5000};
    if (ghostty_terminal_new(nullptr, &terminal, options) != GHOSTTY_SUCCESS) return nullptr;
    return terminal;
}

// Mirrors bridge.cpp's Anchor class.
struct ProbeAnchor {
    GhosttyTrackedGridRef ref = nullptr;
    uint64_t row = 0;
    uint64_t origin = next_epoch();
    bool bound = false;
    bool fresh = true;
    bool last_ref_valid = false;
    bool last_started_epoch = false;

    ~ProbeAnchor() {
        if (ref) ghostty_tracked_grid_ref_free(ref);
    }

    void restart() {
        origin = next_epoch();
        fresh = true;
    }

    void follow(GhosttyTerminal terminal, uint16_t rows) {
        last_ref_valid = false;
        last_started_epoch = false;
        GhosttyPointCoordinate at{};
        if (!fresh && bound &&
            ghostty_tracked_grid_ref_point(ref, GHOSTTY_POINT_TAG_SCREEN, &at) == GHOSTTY_SUCCESS &&
            at.y <= row - origin) {
            origin = row - at.y;
            last_ref_valid = true;
        } else if (!fresh) {
            origin = next_epoch();
            last_started_epoch = true;
        }
        fresh = false;
        GhosttyPoint newest{};
        newest.tag = GHOSTTY_POINT_TAG_ACTIVE;
        newest.value.coordinate = {0, static_cast<uint32_t>(rows - 1)};
        const bool moved = ref
            ? ghostty_tracked_grid_ref_set(ref, terminal, newest) == GHOSTTY_SUCCESS
            : ghostty_terminal_grid_ref_track(terminal, newest, &ref) == GHOSTTY_SUCCESS;
        if (!moved) return;
        bound = ghostty_tracked_grid_ref_point(ref, GHOSTTY_POINT_TAG_SCREEN, &at) == GHOSTTY_SUCCESS;
        if (!bound) return;
        row = origin + at.y;
        publish_position(row);
    }
};

static void test_vt_facts() {
    auto terminal = new_terminal();
    int next = 1;
    lines(terminal, next, 20000);
    const auto full = bar(terminal);
    std::printf("info  max_scrollback=5000 retention                      %s\n", describe(terminal).c_str());
    check(full.total >= 500 && full.total <= 2000, "byte budget keeps ~1 page of history",
        "total=" + std::to_string(full.total));

    // Case 1: scrolled up 50 rows; pruning drops offset while top text stays unchanged.
    scroll_delta(terminal, -50);
    const auto held = bar(terminal);
    const std::string held_top = top_row(terminal);
    bool offset_dropped = false;
    bool top_stayed = false;
    for (int burst = 1; burst <= 400; ++burst) {
        lines(terminal, next, 5);
        const auto now = bar(terminal);
        if (now.offset < held.offset) {
            offset_dropped = true;
            top_stayed = (top_row(terminal) == held_top);
            std::printf("info  shallow prune burst %d (+%d lines)                %llu -> %llu, top=%s (was %s)\n",
                burst, burst * 5, static_cast<unsigned long long>(held.offset),
                static_cast<unsigned long long>(now.offset), top_row(terminal).c_str(), held_top.c_str());
            break;
        }
    }
    check(offset_dropped && top_stayed, "shallow prune lowers offset while top text stays", held_top);

    // Case 2: scrolled up 300 rows; pruning removes the pinned row and offset clamps to 0.
    scroll_bottom(terminal);
    scroll_delta(terminal, -300);
    const std::string deep_top = top_row(terminal);
    bool clamped_to_zero = false;
    for (int burst = 1; burst <= 400; ++burst) {
        lines(terminal, next, 5);
        const auto now = bar(terminal);
        if (now.offset == 0 && top_row(terminal) != deep_top) {
            clamped_to_zero = true;
            std::printf("info  deep prune burst %d (+%d lines)                   offset=0, top=%s (was %s)\n",
                burst, burst * 5, top_row(terminal).c_str(), deep_top.c_str());
            break;
        }
    }
    check(clamped_to_zero, "deep prune removes pinned row and clamps offset to 0", deep_top);
    ghostty_terminal_free(terminal);
}

static void test_anchor_pruning_and_burst() {
    auto terminal = new_terminal();
    int next = 1;
    lines(terminal, next, 20000);
    scroll_delta(terminal, -50);
    const auto start = bar(terminal);
    const std::string start_top = top_row(terminal);

    ProbeAnchor anchor;
    anchor.follow(terminal, 24);
    const uint64_t pinned_pos = anchor.origin + start.offset;
    uint64_t prev_origin = anchor.origin;
    int prunes = 0, stable = 0;
    bool drifted = false;
    for (int burst = 1; burst <= 400; ++burst) {
        lines(terminal, next, 5);
        anchor.follow(terminal, 24);
        const auto now = bar(terminal);
        if (anchor.origin != prev_origin) {
            ++prunes;
            prev_origin = anchor.origin;
        }
        const bool same_text = (top_row(terminal) == start_top);
        if (same_text) {
            if (anchor.origin + now.offset == pinned_pos) ++stable;
            else drifted = true;
        }
    }
    check(prunes > 0 && stable > 0 && !drifted, "origin + offset stays fixed while pinned through prunes",
        "prunes=" + std::to_string(prunes) + " stable=" + std::to_string(stable));

    // Burst longer than the retained history between frames -> ref lost -> new epoch.
    const uint64_t before_burst = anchor.origin + bar(terminal).total - 1;
    lines(terminal, next, 5000);
    anchor.follow(terminal, 24);
    check(!anchor.last_ref_valid && anchor.last_started_epoch && anchor.origin > before_burst,
        "burst past retention loses ref and starts new epoch",
        "origin=" + std::to_string(anchor.origin) + " > " + std::to_string(before_burst));
    ghostty_terminal_free(terminal);
}

static void test_anchor_ed3_ris_resize_alt() {
    // ED3 (CSI 3 J): keeps the ref, erases scrollback, and origin jumps by erased rows.
    {
        auto terminal = new_terminal();
        int next = 1;
        lines(terminal, next, 500);
        ProbeAnchor anchor;
        anchor.follow(terminal, 24);
        const auto before_bar = bar(terminal);
        const uint64_t before_origin = anchor.origin;
        const uint64_t before_active_pos = before_origin + before_bar.offset;
        write_str(terminal, "\x1b[3J");
        anchor.follow(terminal, 24);
        const auto after_bar = bar(terminal);
        const uint64_t erased = before_bar.total - after_bar.total;
        check(anchor.last_ref_valid && erased > 0 &&
            anchor.origin == before_origin + erased &&
            anchor.origin + after_bar.offset == before_active_pos,
            "ED3 keeps ref and origin jumps by erased rows",
            "erased=" + std::to_string(erased) + " delta_origin=" +
                std::to_string(anchor.origin - before_origin));
        ghostty_terminal_free(terminal);
    }

    // RIS (ESC c): resets the terminal, loses the ref, starts a new epoch.
    {
        auto terminal = new_terminal();
        int next = 1;
        lines(terminal, next, 500);
        ProbeAnchor anchor;
        anchor.follow(terminal, 24);
        const uint64_t before_max = anchor.origin + bar(terminal).total - 1;
        write_str(terminal, "\x1b" "c");
        anchor.follow(terminal, 24);
        std::printf("info  RIS ref_valid=%d started_epoch=%d origin=%llu before_max=%llu\n",
            anchor.last_ref_valid, anchor.last_started_epoch,
            static_cast<unsigned long long>(anchor.origin),
            static_cast<unsigned long long>(before_max));
        check(!anchor.last_ref_valid && anchor.last_started_epoch && anchor.origin > before_max,
            "RIS loses ref and starts new epoch",
            "origin=" + std::to_string(anchor.origin));
        ghostty_terminal_free(terminal);
    }

    // Resize and jiggle (80x24 -> 79x24 -> 80x24): restart() forces a new epoch.
    {
        auto terminal = new_terminal();
        int next = 1;
        lines(terminal, next, 500);
        ProbeAnchor anchor;
        anchor.follow(terminal, 24);
        const uint64_t before_max = anchor.origin + bar(terminal).total - 1;
        ghostty_terminal_resize(terminal, 79, 24, 0, 0);
        anchor.restart();
        ghostty_terminal_resize(terminal, 80, 24, 0, 0);
        anchor.restart();
        anchor.follow(terminal, 24);
        check(anchor.origin > before_max,
            "resize and jiggle start new epoch above prior rows",
            "origin=" + std::to_string(anchor.origin) + " > " + std::to_string(before_max));
        ghostty_terminal_free(terminal);
    }

    // Alternate screen round trip (CSI ?1049h / l) with output on both screens:
    // encode_frame skips follow() on alt screen, so the primary anchor survives intact.
    {
        auto terminal = new_terminal();
        int next = 1;
        lines(terminal, next, 200);
        scroll_delta(terminal, -40);
        ProbeAnchor anchor;
        anchor.follow(terminal, 24);
        const uint64_t saved_origin = anchor.origin;
        const uint64_t saved_pos = anchor.origin + bar(terminal).offset;
        const std::string saved_top = top_row(terminal);
        write_str(terminal, "\x1b[?1049h");
        lines(terminal, next, 100);
        write_str(terminal, "\x1b[?1049l");
        anchor.follow(terminal, 24);
        check(anchor.last_ref_valid && anchor.origin == saved_origin &&
            anchor.origin + bar(terminal).offset == saved_pos && top_row(terminal) == saved_top,
            "alternate screen round trip preserves primary anchor",
            "top=" + top_row(terminal));
        ghostty_terminal_free(terminal);
    }
}

int main() {
    test_vt_facts();
    test_anchor_pruning_and_burst();
    test_anchor_ed3_ris_resize_alt();
    std::printf("%s\n", failures == 0 ? "all ok" : "failures present");
    return failures == 0 ? 0 : 1;
}
