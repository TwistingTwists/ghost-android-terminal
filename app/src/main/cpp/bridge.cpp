#include <jni.h>
#include "command_selection.h"
#include "frame_delta.h"
#include "text_contrast.h"
#include "vt_scan.h"
#include <ghostty/vt.h>
#include <algorithm>
#include <array>
#include <atomic>
#include <cerrno>
#include <chrono>
#include <cstdint>
#include <csignal>
#include <cstdlib>
#include <cstring>
#include <fcntl.h>
#include <memory>
#include <optional>
#include <poll.h>
#include <string>
#include <sys/eventfd.h>
#include <sys/ioctl.h>
#include <sys/wait.h>
#include <unistd.h>
#include <unordered_map>
#include <vector>

#define JNI(name) Java_dev_local_ghostterm_runtime_Native_##name
#define PTY_JNI(name) Java_dev_local_ghostterm_runtime_PtyNative_##name
// Paste lives in its own Kotlin object, so its symbols carry that class: same library, one load.
#define PASTE_JNI(name) Java_dev_local_ghostterm_runtime_PasteNative_##name

static void fail(JNIEnv* env, const char* message) {
    env->ThrowNew(env->FindClass("java/io/IOException"), message);
}

static std::vector<std::string> strings(JNIEnv* env, jobjectArray input) {
    std::vector<std::string> output;
    for (jsize index = 0; index < env->GetArrayLength(input); ++index) {
        auto str = static_cast<jstring>(env->GetObjectArrayElement(input, index));
        const char* chars = env->GetStringUTFChars(str, nullptr);
        output.emplace_back(chars);
        env->ReleaseStringUTFChars(str, chars);
        env->DeleteLocalRef(str);
    }
    return output;
}

static std::vector<char*> cstrings(std::vector<std::string>& input) {
    std::vector<char*> output;
    for (auto& item : input) output.push_back(item.data());
    output.push_back(nullptr);
    return output;
}

extern "C" JNIEXPORT jintArray JNICALL JNI(spawn)(
    JNIEnv* env, jobject, jobjectArray command, jobjectArray environment, jint columns, jint rows
) {
    auto arguments = strings(env, command);
    auto variables = strings(env, environment);
    auto argv = cstrings(arguments);
    auto envp = cstrings(variables);
    const char* executable = argv[0];
    char slave[128];
    const int master = posix_openpt(O_RDWR | O_NOCTTY | O_CLOEXEC | O_NONBLOCK);
    if (master < 0 || grantpt(master) < 0 || unlockpt(master) < 0 ||
        ptsname_r(master, slave, sizeof(slave)) != 0) {
        if (master >= 0) close(master);
        fail(env, "Could not open a pseudoterminal.");
        return nullptr;
    }
    const int tty = open(slave, O_RDWR | O_NOCTTY | O_CLOEXEC);
    if (tty < 0) {
        close(master);
        fail(env, "Could not open the PTY slave.");
        return nullptr;
    }
    struct winsize size{static_cast<unsigned short>(rows), static_cast<unsigned short>(columns), 0, 0};
    ioctl(tty, TIOCSWINSZ, &size);
    const pid_t pid = fork();
    if (pid == 0) {
        close(master);
        if (setsid() == -1 || ioctl(tty, TIOCSCTTY, 0) == -1) _exit(125);
        for (int fd = 0; fd <= 2; ++fd) {
            if (dup2(tty, fd) == -1) _exit(125);
        }
        if (tty > 2) close(tty);
        // Android runtime threads inherit blocked signals. Start the interactive
        // shell with normal job-control dispositions and an empty signal mask.
        for (int sig : {SIGINT, SIGQUIT, SIGTSTP, SIGTTIN, SIGTTOU, SIGPIPE, SIGCHLD, SIGHUP})
            signal(sig, SIG_DFL);
        sigset_t mask;
        sigemptyset(&mask);
        sigprocmask(SIG_SETMASK, &mask, nullptr);
        execve(executable, argv.data(), envp.data());
        constexpr char message[] = "Could not execute shell or PRoot.\r\n";
        write(2, message, sizeof(message) - 1);
        _exit(126);
    }
    close(tty);
    if (pid < 0) {
        close(master);
        fail(env, "Could not fork a shell.");
        return nullptr;
    }
    jint pair[] = {master, pid};
    auto output = env->NewIntArray(2);
    env->SetIntArrayRegion(output, 0, 2, pair);
    return output;
}

static void write_pty(GhosttyTerminal, void* context, const uint8_t* data, size_t length) {
    auto fd = *static_cast<int*>(context);
    while (length > 0) {
        const auto count = write(fd, data, length);
        if (count < 0 && errno == EINTR) continue;
        if (count <= 0) return;
        data += count;
        length -= count;
    }
}

// A frame stamp spans pure viewport moves. Parsing, resize, replay or a new engine
// invalidates all earlier overlapping rows, even for a byte-identical screen.
static uint64_t next_generation() {
    static std::atomic<uint64_t> next{1};
    return next.fetch_add(1, std::memory_order_relaxed);
}

// The highest row position any engine in this process has published. A new epoch starts above
// it, so a replacement engine (a Ghost Link reconnect) never names an earlier row again.
static std::atomic<uint64_t> highest_position{0};

static uint64_t next_epoch() {
    return highest_position.fetch_add(1, std::memory_order_relaxed) + 1;
}

static void publish_position(uint64_t position) {
    auto seen = highest_position.load(std::memory_order_relaxed);
    while (seen < position &&
        !highest_position.compare_exchange_weak(seen, position, std::memory_order_relaxed)) {}
}

/**
 * Names primary rows across pruning: position = origin + scrollbar offset is the same row while it
 * survives, even though pruning lowers its offset. Equal positions mean the same row, not the same
 * cells; only an equal generation lets the JVM reuse rows.
 *
 * ```
 * Anchored(A) --[local frame, new generation, ref valid, set ok]--> Anchored(A')
 * Anchored(A) --[ref lost | new width | new Engine]--> new epoch: origin = highest published + 1
 * ```
 *
 * One tracked reference sits on the newest primary row, whose absolute index is A, and
 * origin = A - screen y of the reference. The viewport is never newer than that row, so a lost
 * reference means the whole old viewport is gone. A reflow keeps the reference but changes the rows
 * above it, so a new width starts an epoch. A new height moves rows between the screen and history
 * without rewrapping them, so positions survive the keyboard. Only encode_frame moves it, from a local frame (primary
 * screen, no mouse tracking). The handle may outlive the terminal: it then reports no value and can
 * still be freed.
 */
class Anchor {
public:
    Anchor() = default;
    Anchor(const Anchor&) = delete;
    Anchor& operator=(const Anchor&) = delete;
    ~Anchor() {
        if (ref) ghostty_tracked_grid_ref_free(ref);
    }

    uint64_t origin() const { return origin_; }

    /** The rows above the reference were rewrapped: name every row again. */
    void restart() {
        origin_ = next_epoch();
        fresh = true;
    }

    void follow(GhosttyTerminal terminal, uint64_t current, uint16_t rows) {
        if (current == generation || rows == 0) return;
        generation = current;
        GhosttyPointCoordinate at{};
        if (!fresh && bound && ghostty_tracked_grid_ref_point(ref, GHOSTTY_POINT_TAG_SCREEN, &at) == GHOSTTY_SUCCESS &&
            at.y <= row - origin_) {
            // Rows only leave above the reference, so the origin only grows within an epoch.
            origin_ = row - at.y;
        } else if (!fresh) {
            origin_ = next_epoch();
        }
        fresh = false;
        GhosttyPoint newest{};
        newest.tag = GHOSTTY_POINT_TAG_ACTIVE;
        newest.value.coordinate = {0, static_cast<uint32_t>(rows - 1)};
        const bool moved = ref ? ghostty_tracked_grid_ref_set(ref, terminal, newest) == GHOSTTY_SUCCESS
            : ghostty_terminal_grid_ref_track(terminal, newest, &ref) == GHOSTTY_SUCCESS;
        // A failed set leaves the reference, and therefore A, where they were.
        if (!moved) return;
        bound = ghostty_tracked_grid_ref_point(ref, GHOSTTY_POINT_TAG_SCREEN, &at) == GHOSTTY_SUCCESS;
        if (!bound) return;
        row = origin_ + at.y;
        publish_position(row);
    }

private:
    GhosttyTrackedGridRef ref = nullptr;
    uint64_t row = 0;  // A, valid while bound
    uint64_t origin_ = next_epoch();
    uint64_t generation = 0;
    bool bound = false;
    bool fresh = true;  // origin_ already starts a new epoch
};

// The terminal colours the user chose, shared by every engine because reconnects and replays
// build new ones. Dark is the built-in look: no default colour is set at all.
static std::atomic<bool> light_theme{false};
// A process that never left dark stays silent, exactly as before the setting existed.
static std::atomic<bool> theme_changed{false};

struct LastFrameState {
    bool valid = false;
    uint16_t columns = 0;
    uint16_t rows = 0;
    GhosttyColorRgb fg{};
    GhosttyColorRgb bg{};
    GhosttyColorRgb cursor{};
    bool cursor_has_value = false;
    GhosttyColorRgb palette[256]{};
    bool light = false;
    bool primary = false;
    bool local = false;
    uint64_t position = 0;
    uint32_t unavailable = 0;
    bool selected = false;
    uint64_t selection_generation = 0;
    bool viewport_mapped = false;
    uint32_t viewport_top = 0;
    std::vector<frame_delta::RowHash> row_hashes;
};

struct PendingRowLink {
    size_t slot = 0;
    std::string uri;
};

struct Engine {
    uint64_t generation = next_generation();
    uint64_t selection_generation = 0;
    // Positions of the rows this engine publishes. Private to encode_frame and apply_size.
    Anchor anchor;
    LastFrameState last_frame;
    std::vector<jchar> frame_output;
    std::vector<jchar> frame_links;
    std::vector<uint32_t> frame_points;
    std::vector<frame_delta::RowHash> frame_row_hashes;
    std::vector<PendingRowLink> row_pending_links;
    std::unordered_map<std::string, jchar> frame_link_ids;
    explicit Engine(int fd) : master(fd) { mouseSize.size = sizeof(mouseSize); }
    ~Engine() {
        ghostty_render_state_row_cells_free(cells);
        ghostty_render_state_row_iterator_free(rows);
        ghostty_render_state_free(render);
        ghostty_mouse_event_free(mouseEvent);
        ghostty_mouse_encoder_free(mouseEncoder);
        ghostty_key_event_free(event);
        ghostty_key_encoder_free(encoder);
        ghostty_terminal_free(terminal);
    }
    int master;
    // The geometry the terminal was last resized to, so a repaint can be forced without
    // asking the JVM for numbers it already gave us.
    int gridColumns = 0;
    int gridRows = 0;
    int gridWidth = 0;
    int gridHeight = 0;
    // Every byte read from the pty is written to the terminal and shown to the scanner. They
    // are counted separately so a test can prove the two saw the same bytes.
    unsigned long long written = 0;
    unsigned long long scanned = 0;
    vt_scan::Scanner scanner;
    bool automaticCommand = false;
    // The theme this engine's default colours hold, and the one its program was last told about.
    // They differ while the engine has no descriptor: attach() delivers what was missed.
    bool light = false;
    std::optional<bool> reported;
    text_contrast::Cache contrast;
    std::optional<terminal_selection::Pane> pane;
    // Reusable read buffer for consume() so large bursts avoid 64 KiB stack frames
    // and remote terminals (which use feed()) pay zero allocation cost.
    std::vector<uint8_t> readBuffer;
    GhosttyTerminal terminal = nullptr;
    GhosttyRenderState render = nullptr;
    GhosttyRenderStateRowIterator rows = nullptr;
    GhosttyRenderStateRowCells cells = nullptr;
    GhosttyKeyEncoder encoder = nullptr;
    GhosttyKeyEvent event = nullptr;
    GhosttyMouseEncoder mouseEncoder = nullptr;
    GhosttyMouseEvent mouseEvent = nullptr;
    GhosttyMouseEncoderSize mouseSize{};
};

static bool answer_color_scheme(GhosttyTerminal, void*, GhosttyColorScheme* scheme) {
    *scheme = light_theme.load() ? GHOSTTY_COLOR_SCHEME_LIGHT : GHOSTTY_COLOR_SCHEME_DARK;
    return true;
}

// Tell a program that subscribed (mode 2031) which theme it now draws on.
static void report_theme(Engine& engine) {
    if (engine.master < 0 || !theme_changed.load() || engine.reported == engine.light) return;
    bool subscribed = false;
    ghostty_terminal_mode_get(engine.terminal, GHOSTTY_MODE_COLOR_SCHEME_REPORT, &subscribed);
    if (!subscribed) return;
    char report[16];
    size_t length = 0;
    const auto scheme = engine.light ? GHOSTTY_COLOR_SCHEME_LIGHT : GHOSTTY_COLOR_SCHEME_DARK;
    if (ghostty_color_scheme_report_encode(scheme, report, sizeof(report), &length) != GHOSTTY_SUCCESS) return;
    write_pty(engine.terminal, &engine.master, reinterpret_cast<const uint8_t*>(report), length);
    engine.reported = engine.light;
}

// Gruvbox Light Hard. Colours 16-255 keep the built-in palette.
static void set_theme(Engine& engine, bool light) {
    static constexpr GhosttyColorRgb paper{0xf9, 0xf5, 0xd7}, ink{0x3c, 0x38, 0x36};
    static constexpr GhosttyColorRgb ansi[] = {
        paper, {0xcc, 0x24, 0x1d}, {0x98, 0x97, 0x1a}, {0xd7, 0x99, 0x21},
        {0x45, 0x85, 0x88}, {0xb1, 0x62, 0x86}, {0x68, 0x9d, 0x6a}, {0x7c, 0x6f, 0x64},
        {0x92, 0x83, 0x74}, {0x9d, 0x00, 0x06}, {0x79, 0x74, 0x0e}, {0xb5, 0x76, 0x14},
        {0x07, 0x66, 0x78}, {0x8f, 0x3f, 0x71}, {0x42, 0x7b, 0x58}, ink,
    };
    GhosttyColorRgb palette[256]{};
    if (light) {
        ghostty_terminal_get(engine.terminal, GHOSTTY_TERMINAL_DATA_COLOR_PALETTE_DEFAULT, palette);
        std::copy(std::begin(ansi), std::end(ansi), palette);
    }
    engine.generation = next_generation();
    engine.last_frame.valid = false;
    engine.light = light;
    ghostty_terminal_set(engine.terminal, GHOSTTY_TERMINAL_OPT_COLOR_FOREGROUND, light ? &ink : nullptr);
    ghostty_terminal_set(engine.terminal, GHOSTTY_TERMINAL_OPT_COLOR_BACKGROUND, light ? &paper : nullptr);
    ghostty_terminal_set(engine.terminal, GHOSTTY_TERMINAL_OPT_COLOR_CURSOR, light ? &ink : nullptr);
    ghostty_terminal_set(engine.terminal, GHOSTTY_TERMINAL_OPT_COLOR_PALETTE, light ? palette : nullptr);
    if (light) return;
    // A render state keeps the last colours it was given once the terminal has none, so an unset
    // background would stay cream. A new one starts from the built-in dark look.
    GhosttyRenderState fresh = nullptr;
    if (ghostty_render_state_new(nullptr, &fresh) != GHOSTTY_SUCCESS) return;
    ghostty_render_state_free(engine.render);
    engine.render = fresh;
}

// Follow the chosen theme. Never call this from a history move: it reuses rows drawn in the
// colours the caller already holds, so a switch there would mix two themes in one frame.
static void sync_theme(Engine& engine) {
    const bool light = light_theme.load();
    if (engine.light != light) set_theme(engine, light);
    report_theme(engine);
}

/** The next frame, read or write of every engine picks this up under its own Kotlin lock. */
extern "C" JNIEXPORT void JNICALL Java_dev_local_ghostterm_runtime_ThemeNative_setLight(JNIEnv*, jobject, jboolean light) {
    if (light) theme_changed.store(true);
    light_theme.store(light);
}

extern "C" JNIEXPORT jlong JNICALL JNI(create)(JNIEnv* env, jobject, jint fd, jint columns, jint rows) {
    auto engine = new Engine(fd);
    GhosttyTerminalOptions options{static_cast<uint16_t>(columns), static_cast<uint16_t>(rows), 5000};
    if (ghostty_terminal_new(nullptr, &engine->terminal, options) != GHOSTTY_SUCCESS ||
        ghostty_render_state_new(nullptr, &engine->render) != GHOSTTY_SUCCESS ||
        ghostty_render_state_row_iterator_new(nullptr, &engine->rows) != GHOSTTY_SUCCESS ||
        ghostty_render_state_row_cells_new(nullptr, &engine->cells) != GHOSTTY_SUCCESS ||
        ghostty_key_encoder_new(nullptr, &engine->encoder) != GHOSTTY_SUCCESS ||
        ghostty_key_event_new(nullptr, &engine->event) != GHOSTTY_SUCCESS ||
        ghostty_mouse_encoder_new(nullptr, &engine->mouseEncoder) != GHOSTTY_SUCCESS ||
        ghostty_mouse_event_new(nullptr, &engine->mouseEvent) != GHOSTTY_SUCCESS) {
        delete engine;
        fail(env, "Could not start the Ghostty terminal.");
        return 0;
    }
    engine->gridColumns = columns;
    engine->gridRows = rows;
    const auto default_cursor = GHOSTTY_TERMINAL_CURSOR_STYLE_BAR;
    const bool default_blink = true;
    ghostty_terminal_set(engine->terminal, GHOSTTY_TERMINAL_OPT_DEFAULT_CURSOR_STYLE, &default_cursor);
    ghostty_terminal_set(engine->terminal, GHOSTTY_TERMINAL_OPT_DEFAULT_CURSOR_BLINK, &default_blink);
    ghostty_terminal_set(engine->terminal, GHOSTTY_TERMINAL_OPT_USERDATA, &engine->master);
    ghostty_terminal_set(engine->terminal, GHOSTTY_TERMINAL_OPT_WRITE_PTY, reinterpret_cast<const void*>(write_pty));
    ghostty_terminal_set(engine->terminal, GHOSTTY_TERMINAL_OPT_COLOR_SCHEME, reinterpret_cast<const void*>(answer_color_scheme));
    sync_theme(*engine);
    return reinterpret_cast<jlong>(engine);
}

extern "C" JNIEXPORT void JNICALL JNI(destroy)(JNIEnv*, jobject, jlong handle) {
    delete reinterpret_cast<Engine*>(handle);
}

/**
 * Points the engine at the pty of a child that was just spawned on it.
 *
 * A session outlives its children: `restart` keeps the same engine — the parser, the scrollback
 * and the frame the user is reading — and only the pty is new, so the engine has to be told about
 * it before its pump polls. The channel is one int, which is why the engine holds a pointer to
 * `master` rather than the value: everything that writes (key, paste, the terminal's own replies)
 * follows the same int.
 */
extern "C" JNIEXPORT void JNICALL JNI(attach)(JNIEnv*, jobject, jlong handle, jint fd) {
    auto& engine = *reinterpret_cast<Engine*>(handle);
    engine.master = fd;
    report_theme(engine);
}

extern "C" JNIEXPORT jboolean JNICALL Java_dev_local_ghostterm_runtime_HistoryNative_primary(
        JNIEnv*, jobject, jlong handle) {
    auto& engine = *reinterpret_cast<Engine*>(handle);
    GhosttyTerminalScreen screen = GHOSTTY_TERMINAL_SCREEN_ALTERNATE;
    return ghostty_terminal_get(engine.terminal, GHOSTTY_TERMINAL_DATA_ACTIVE_SCREEN, &screen)
        == GHOSTTY_SUCCESS && screen == GHOSTTY_TERMINAL_SCREEN_PRIMARY;
}

// The pump owns this descriptor for one child. Signals persist across the gap
// between checking the shell state and entering poll().
extern "C" JNIEXPORT jint JNICALL JNI(openWakeFd)(JNIEnv*, jobject) {
    return eventfd(0, EFD_NONBLOCK | EFD_CLOEXEC);
}

extern "C" JNIEXPORT void JNICALL JNI(wakePump)(JNIEnv*, jobject, jint wakeFd) {
    if (wakeFd < 0) return;
    const uint64_t signal = 1;
    while (write(wakeFd, &signal, sizeof(signal)) < 0 && errno == EINTR) {}
}

extern "C" JNIEXPORT void JNICALL JNI(closeWakeFd)(JNIEnv*, jobject, jint wakeFd) {
    if (wakeFd >= 0) close(wakeFd);
}

extern "C" JNIEXPORT jint JNICALL JNI(pump)(JNIEnv*, jobject, jint master, jint wakeFd, jint timeoutMs) {
    struct pollfd inputs[] = {{master, POLLIN, 0}, {wakeFd, POLLIN, 0}};
    int timeout = timeoutMs;
    // Bound shutdown latency if eventfd allocation failed.
    if (wakeFd < 0 && (timeout < 0 || timeout > 250)) timeout = 250;
    const int ready = poll(inputs, 2, timeout);
    if (ready < 0) return errno == EINTR ? 0 : -1;
    if (inputs[1].revents & POLLIN) {
        uint64_t count;
        while (read(wakeFd, &count, sizeof(count)) < 0 && errno == EINTR) {}
    }
    if (!inputs[0].revents) return 0;
    return 1;
}

// Every VT mutation goes through write_vt, apply_size, set_selection or set_theme, which stamp a new
// generation so no earlier overlapping row is reused. tools/test_native_generation.py enforces it.
// Viewport-only scrolling is deliberately unstamped: it changes no cells.
static void write_vt(Engine& engine, const uint8_t* data, size_t length) {
    engine.generation = next_generation();
    ghostty_terminal_vt_write(engine.terminal, data, length);
}

static bool set_selection(Engine& engine, const GhosttySelection* selection) {
    engine.generation = next_generation();
    ++engine.selection_generation;
    engine.last_frame.valid = false;
    return ghostty_terminal_set(engine.terminal, GHOSTTY_TERMINAL_OPT_SELECTION, selection) == GHOSTTY_SUCCESS;
}

// Per-slice limits keep PTY bursts fast without starving resize/key/close on PtyShell.lock.
constexpr size_t kConsumeBufferBytes = 65536;
constexpr size_t kConsumeSliceBytes = 512 * 1024;
constexpr auto kConsumeSliceDuration = std::chrono::milliseconds(4);

// Returns -1 on EOF/error, 0 on EAGAIN with no bytes, 1 when drained to EAGAIN after reading,
// or 2 when the slice budget was reached and more bytes may still be buffered.
extern "C" JNIEXPORT jint JNICALL JNI(consume)(JNIEnv*, jobject, jlong handle) {
    auto& engine = *reinterpret_cast<Engine*>(handle);
    sync_theme(engine);
    if (engine.readBuffer.size() < kConsumeBufferBytes) {
        engine.readBuffer.resize(kConsumeBufferBytes);
    }
    const auto started = std::chrono::steady_clock::now();
    size_t total = 0;
    while (total < kConsumeSliceBytes) {
        const auto count = read(engine.master, engine.readBuffer.data(), engine.readBuffer.size());
        if (count < 0 && errno == EINTR) continue;
        if (count < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) return total > 0 ? 1 : 0;
        if (count <= 0) return -1;
        // The scanner reads the same bytes the terminal is about to parse, and only reports:
        // the buffer it is handed is what the terminal parses, unchanged.
        engine.scanner.scan(engine.readBuffer.data(), static_cast<size_t>(count));
        engine.scanned += static_cast<unsigned long long>(count);
        write_vt(engine, engine.readBuffer.data(), static_cast<size_t>(count));
        engine.written += static_cast<unsigned long long>(count);
        total += static_cast<size_t>(count);
        if (std::chrono::steady_clock::now() - started >= kConsumeSliceDuration) return 2;
    }
    return 2;
}

static void write_all_fd(JNIEnv* env, int fd, jbyteArray payload) {
    const jsize len = env->GetArrayLength(payload);
    if (len <= 0) return;
    constexpr jsize kStackBytes = 4096;
    jbyte stackBuf[kStackBytes];
    std::unique_ptr<jbyte[]> heapBuf;
    jbyte* data = stackBuf;
    if (len > kStackBytes) {
        heapBuf.reset(new jbyte[static_cast<size_t>(len)]);
        data = heapBuf.get();
    }
    env->GetByteArrayRegion(payload, 0, len, data);
    if (env->ExceptionCheck()) return;
    const size_t total = static_cast<size_t>(len);
    size_t offset = 0;
    while (offset < total) {
        const auto count = write(fd, data + offset, total - offset);
        if (count < 0 && errno == EINTR) continue;
        if (count > 0) {
            offset += static_cast<size_t>(count);
            continue;
        }
        if (count < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) {
            const auto deadline = std::chrono::steady_clock::now() + std::chrono::milliseconds(500);
            bool ready = false;
            while (true) {
                const auto now = std::chrono::steady_clock::now();
                if (now >= deadline) break;
                const int remaining = static_cast<int>(
                    std::chrono::duration_cast<std::chrono::milliseconds>(deadline - now).count());
                struct pollfd output{fd, POLLOUT, 0};
                const int polled = poll(&output, 1, std::max(remaining, 1));
                if (polled < 0 && errno == EINTR) continue;
                if (polled > 0 && (output.revents & (POLLERR | POLLHUP | POLLNVAL))) break;
                if (polled > 0 && (output.revents & POLLOUT)) {
                    ready = true;
                    break;
                }
                break;
            }
            if (ready) continue;
        }
        fail(env, "The shell could not accept all of the input.");
        return;
    }
}

extern "C" JNIEXPORT void JNICALL JNI(send)(JNIEnv* env, jobject, jlong handle, jbyteArray payload) {
    auto& engine = *reinterpret_cast<Engine*>(handle);
    write_all_fd(env, engine.master, payload);
}

extern "C" JNIEXPORT void JNICALL PTY_JNI(writeFd)(JNIEnv* env, jobject, jint fd, jbyteArray payload) {
    write_all_fd(env, fd, payload);
}

extern "C" JNIEXPORT void JNICALL PTY_JNI(stopProcess)(JNIEnv*, jobject, jint pid) {
    if (pid <= 0) return;
    if (kill(-pid, SIGKILL) < 0 && errno == ESRCH) kill(pid, SIGKILL);
}

extern "C" JNIEXPORT void JNICALL JNI(key)(JNIEnv*, jobject, jlong handle, jint index, jboolean shift, jboolean ctrl, jboolean alt) {
    auto& engine = *reinterpret_cast<Engine*>(handle);
    constexpr GhosttyKey keys[] = {
        GHOSTTY_KEY_ESCAPE, GHOSTTY_KEY_TAB, GHOSTTY_KEY_ENTER, GHOSTTY_KEY_BACKSPACE,
        GHOSTTY_KEY_ARROW_UP, GHOSTTY_KEY_ARROW_DOWN, GHOSTTY_KEY_ARROW_LEFT, GHOSTTY_KEY_ARROW_RIGHT,
        GHOSTTY_KEY_HOME, GHOSTTY_KEY_END, GHOSTTY_KEY_PAGE_UP, GHOSTTY_KEY_PAGE_DOWN, GHOSTTY_KEY_DELETE,
    };
    if (index < 0 || static_cast<size_t>(index) >= sizeof(keys) / sizeof(keys[0])) return;
    ghostty_key_encoder_setopt_from_terminal(engine.encoder, engine.terminal);
    ghostty_key_event_set_action(engine.event, GHOSTTY_KEY_ACTION_PRESS);
    ghostty_key_event_set_key(engine.event, keys[index]);
    const GhosttyMods modifiers = (shift ? GHOSTTY_MODS_SHIFT : 0) |
        (ctrl ? GHOSTTY_MODS_CTRL : 0) | (alt ? GHOSTTY_MODS_ALT : 0);
    ghostty_key_event_set_mods(engine.event, modifiers);
    char data[128];
    size_t length = 0;
    if (ghostty_key_encoder_encode(engine.encoder, engine.event, data, sizeof(data), &length) == GHOSTTY_SUCCESS) {
        write_pty(engine.terminal, &engine.master, reinterpret_cast<uint8_t*>(data), length);
    }
}

extern "C" JNIEXPORT jboolean JNICALL PASTE_JNI(bracketedPaste)(JNIEnv*, jobject, jlong handle) {
    auto& engine = *reinterpret_cast<Engine*>(handle);
    bool enabled = false;
    ghostty_terminal_mode_get(engine.terminal, GHOSTTY_MODE_BRACKETED_PASTE, &enabled);
    return enabled;
}

// What Ghostty asks before it sends a paste: a newline or a bracketed paste terminator in the text
// would let the paste end early and run whatever follows, so the caller can warn instead.
extern "C" JNIEXPORT jboolean JNICALL PASTE_JNI(pasteSafe)(JNIEnv* env, jobject, jbyteArray text) {
    const jsize len = env->GetArrayLength(text);
    if (len <= 0) return ghostty_paste_is_safe("", 0) ? JNI_TRUE : JNI_FALSE;
    auto* raw = env->GetByteArrayElements(text, nullptr);
    if (!raw) return JNI_FALSE;
    const bool safe = ghostty_paste_is_safe(reinterpret_cast<const char*>(raw), static_cast<size_t>(len));
    env->ReleaseByteArrayElements(text, raw, JNI_ABORT);
    return safe ? JNI_TRUE : JNI_FALSE;
}

// Encode paste text the way the terminal does: unsafe control bytes (NUL, ESC, DEL) become spaces,
// and when the remote enabled mode 2004 the text is wrapped in bracketed paste markers. The library
// rewrites its input buffer, so it is handed a private copy, and it adds at most the two 6-byte
// markers to the result.
extern "C" JNIEXPORT jbyteArray JNICALL PASTE_JNI(pasteEncode)(
    JNIEnv* env, jobject, jbyteArray text, jboolean bracketed
) {
    const jsize len = env->GetArrayLength(text);
    if (len < 0 || static_cast<size_t>(len) > static_cast<size_t>(INT32_MAX) - 12u) {
        fail(env, "Could not encode the paste.");
        return nullptr;
    }
    const size_t inputLen = static_cast<size_t>(len);
    const size_t initialCap = inputLen + (bracketed ? 12u : 0u);
    constexpr size_t kStackInputBytes = 4096;
    char stackScratch[kStackInputBytes + kStackInputBytes + 12];
    std::unique_ptr<char[]> heapScratch;
    char* inBuf = stackScratch;
    char* outBuf = stackScratch + kStackInputBytes;
    if (inputLen > kStackInputBytes) {
        heapScratch.reset(new char[inputLen + initialCap]);
        inBuf = heapScratch.get();
        outBuf = heapScratch.get() + inputLen;
    }
    if (len > 0) {
        env->GetByteArrayRegion(text, 0, len, reinterpret_cast<jbyte*>(inBuf));
        if (env->ExceptionCheck()) return nullptr;
    }

    size_t written = 0;
    GhosttyResult result = ghostty_paste_encode(
        inBuf, inputLen, bracketed, outBuf, initialCap, &written);

    std::unique_ptr<char[]> grownOut;
    if (result == GHOSTTY_OUT_OF_SPACE) {
        if (written > static_cast<size_t>(INT32_MAX)) {
            fail(env, "Could not encode the paste.");
            return nullptr;
        }
        if (len > 0) {
            env->GetByteArrayRegion(text, 0, len, reinterpret_cast<jbyte*>(inBuf));
            if (env->ExceptionCheck()) return nullptr;
        }
        grownOut.reset(new char[written]);
        outBuf = grownOut.get();
        result = ghostty_paste_encode(inBuf, inputLen, bracketed, outBuf, written, &written);
    }

    if (result != GHOSTTY_SUCCESS) {
        fail(env, "Could not encode the paste.");
        return nullptr;
    }
    auto output = env->NewByteArray(static_cast<jsize>(written));
    if (output == nullptr) return nullptr;
    if (written > 0) {
        env->SetByteArrayRegion(
            output, 0, static_cast<jsize>(written), reinterpret_cast<const jbyte*>(outBuf));
    }
    return output;
}

static void apply_size(Engine& engine, int columns, int rows, int width, int height) {
    engine.generation = next_generation();
    if (engine.pane && (columns != engine.gridColumns || rows != engine.gridRows)) {
        set_selection(engine, nullptr);
        engine.pane.reset();
    }
    ghostty_terminal_resize(engine.terminal, columns, rows, width, height);
    // A keyboard changes only the height, which keeps every row. Only a new width rewraps them.
    if (columns != engine.gridColumns) engine.anchor.restart();
    engine.last_frame.valid = false;
    engine.gridColumns = columns;
    engine.gridRows = rows;
    engine.gridWidth = width;
    engine.gridHeight = height;
    engine.mouseSize.screen_width = columns * width;
    engine.mouseSize.screen_height = rows * height;
    engine.mouseSize.cell_width = width;
    engine.mouseSize.cell_height = height;
    struct winsize size{
        static_cast<unsigned short>(rows), static_cast<unsigned short>(columns),
        static_cast<unsigned short>(engine.mouseSize.screen_width),
        static_cast<unsigned short>(engine.mouseSize.screen_height),
    };
    ioctl(engine.master, TIOCSWINSZ, &size);
}

extern "C" JNIEXPORT void JNICALL JNI(resize)(
    JNIEnv*, jobject, jlong handle, jint columns, jint rows, jint width, jint height
) {
    auto& engine = *reinterpret_cast<Engine*>(handle);
    apply_size(engine, columns, rows, width, height);
}

// What a resync reports back: which actions it took, and what it found in the parser.
enum ResyncAction : jint {
    RESYNC_CANCELLED = 1 << 0,
    RESYNC_SOFT_RESET = 1 << 1,
    RESYNC_JIGGLED = 1 << 2,
    RESYNC_STATE_SHIFT = 8,
};

/**
 * One column narrower and back, so the child — and, behind a transport, the remote program — sees
 * a window-size change. The only way to ask a full-screen program to repaint from this side.
 */
static bool jiggle(Engine& engine) {
    // Read before the first resize: apply_size() writes the new geometry back into the engine.
    const int columns = engine.gridColumns;
    const int rows = engine.gridRows;
    if (columns >= 3) {
        apply_size(engine, columns - 1, rows, engine.gridWidth, engine.gridHeight);
    } else if (rows >= 3) {
        apply_size(engine, columns, rows - 1, engine.gridWidth, engine.gridHeight);
    } else {
        return false;
    }
    apply_size(engine, columns, rows, engine.gridWidth, engine.gridHeight);
    return true;
}

/**
 * Cancels a sequence the parser is half-way through, and only when there is one: in the ground
 * state CAN is a control byte the terminal draws, so nothing is written there.
 *
 * Returns the parser state it found, shifted, plus [RESYNC_CANCELLED] when it fed the cancel.
 */
static jint cancel_pending(Engine& engine) {
    jint report = static_cast<jint>(engine.scanner.at()) << RESYNC_STATE_SHIFT;
    if (!engine.scanner.pending()) return report;
    constexpr uint8_t cancel[] = {0x18};
    engine.scanner.scan(cancel, sizeof(cancel));
    write_vt(engine, cancel, sizeof(cancel));
    // The cancel is ours, not the stream's: what it lit up is not news for the JVM.
    engine.scanner.take();
    return report | RESYNC_CANCELLED;
}

/**
 * The reconnect boundary, in one call: cancel a half-read escape sequence, put the modes back to
 * their defaults, then make the grid one column narrower and back so the child (and, behind a
 * real transport, the remote program) sees a window-size change and repaints.
 *
 * Order matters. A cut inside `ESC[48;5;` leaves the parser waiting for a final byte, so the
 * next bytes to arrive — `Terminated`, a prompt, the first bytes of the reattached stream — are
 * eaten as its parameters. CAN aborts any sequence in this grammar, string states included
 * (verified against this build of libghostty-vt by tools/diag/ssh-drop/vt_resync.cpp), so the
 * cancel is fed through the parser before anything else can reach it.
 */
extern "C" JNIEXPORT jint JNICALL JNI(resync)(JNIEnv*, jobject, jlong handle) {
    auto& engine = *reinterpret_cast<Engine*>(handle);
    engine.last_frame.valid = false;
    jint report = cancel_pending(engine);
    constexpr uint8_t soft_reset[] = {0x1b, '[', '!', 'p'};  // DECSTR
    engine.scanner.scan(soft_reset, sizeof(soft_reset));
    write_vt(engine, soft_reset, sizeof(soft_reset));
    report |= RESYNC_SOFT_RESET;
    // The bytes above are ours, not the stream's: what they lit up is not news for the JVM.
    engine.scanner.take();
    if (jiggle(engine)) report |= RESYNC_JIGGLED;
    return report;
}

/** The milestones seen since the last call: clear, RIS, DECSTR, OSC 133. */
extern "C" JNIEXPORT jint JNICALL JNI(events)(JNIEnv*, jobject, jlong handle) {
    return reinterpret_cast<Engine*>(handle)->scanner.take();
}

/** Bytes the scanner saw and bytes the terminal got: equal unless a byte was dropped. */
extern "C" JNIEXPORT jlongArray JNICALL JNI(counters)(JNIEnv* env, jobject, jlong handle) {
    auto& engine = *reinterpret_cast<Engine*>(handle);
    jlong pair[] = {static_cast<jlong>(engine.scanned), static_cast<jlong>(engine.written)};
    auto output = env->NewLongArray(2);
    if (output) env->SetLongArrayRegion(output, 0, 2, pair);
    return output;
}

extern "C" JNIEXPORT void JNICALL JNI(scroll)(JNIEnv*, jobject, jlong handle, jint lines) {
    auto& engine = *reinterpret_cast<Engine*>(handle);
    GhosttyTerminalScrollViewport scroll{};
    scroll.tag = lines == 0 ? GHOSTTY_SCROLL_VIEWPORT_BOTTOM : GHOSTTY_SCROLL_VIEWPORT_DELTA;
    scroll.value.delta = lines;
    ghostty_terminal_scroll_viewport(engine.terminal, scroll);
}

static bool mouse_tracking(const Engine& engine) {
    bool tracking = false;
    ghostty_terminal_get(engine.terminal, GHOSTTY_TERMINAL_DATA_MOUSE_TRACKING, &tracking);
    return tracking;
}

static void prepare_mouse(Engine& engine, float x, float y, GhosttyMouseButton button, GhosttyMods modifiers) {
    ghostty_mouse_encoder_setopt_from_terminal(engine.mouseEncoder, engine.terminal);
    ghostty_mouse_encoder_setopt(engine.mouseEncoder, GHOSTTY_MOUSE_ENCODER_OPT_SIZE, &engine.mouseSize);
    ghostty_mouse_event_set_position(engine.mouseEvent, {x, y});
    ghostty_mouse_event_set_action(engine.mouseEvent, GHOSTTY_MOUSE_ACTION_PRESS);
    ghostty_mouse_event_set_button(engine.mouseEvent, button);
    ghostty_mouse_event_set_mods(engine.mouseEvent, modifiers);
}

extern "C" JNIEXPORT jboolean JNICALL JNI(tapInput)(
    JNIEnv*, jobject, jlong handle, jfloat x, jfloat y, jboolean shift, jboolean ctrl, jboolean alt
) {
    auto& engine = *reinterpret_cast<Engine*>(handle);
    if (!(x >= 0 && x < engine.mouseSize.screen_width && y >= 0 && y < engine.mouseSize.screen_height) ||
        !mouse_tracking(engine)) return false;

    GhosttyTerminalScrollbar viewport{};
    if (ghostty_terminal_get(engine.terminal, GHOSTTY_TERMINAL_DATA_SCROLLBAR, &viewport) == GHOSTTY_SUCCESS &&
        viewport.offset + viewport.len < viewport.total) return false;

    const GhosttyMods modifiers = (shift ? GHOSTTY_MODS_SHIFT : 0) |
        (ctrl ? GHOSTTY_MODS_CTRL : 0) | (alt ? GHOSTTY_MODS_ALT : 0);
    prepare_mouse(engine, x, y, GHOSTTY_MOUSE_BUTTON_LEFT, modifiers);

    char data[128];
    size_t press = 0;
    if (ghostty_mouse_encoder_encode(engine.mouseEncoder, engine.mouseEvent, data, sizeof(data), &press)
        != GHOSTTY_SUCCESS || press == 0) return false;
    ghostty_mouse_event_set_action(engine.mouseEvent, GHOSTTY_MOUSE_ACTION_RELEASE);
    size_t release = 0;
    if (ghostty_mouse_encoder_encode(engine.mouseEncoder, engine.mouseEvent, data + press, sizeof(data) - press, &release)
        != GHOSTTY_SUCCESS) release = 0;
    write_pty(engine.terminal, &engine.master, reinterpret_cast<const uint8_t*>(data), press + release);
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL JNI(scrollInput)(
    JNIEnv*, jobject, jlong handle, jint lines, jfloat x, jfloat y
) {
    auto& engine = *reinterpret_cast<Engine*>(handle);
    if (engine.mouseSize.cell_width == 0 || engine.mouseSize.cell_height == 0) return false;

    char data[64];
    size_t length = 0;
    if (mouse_tracking(engine)) {
        prepare_mouse(engine,
            std::clamp(x, 0.0f, static_cast<float>(engine.mouseSize.screen_width - 1)),
            std::clamp(y, 0.0f, static_cast<float>(engine.mouseSize.screen_height - 1)),
            lines < 0 ? GHOSTTY_MOUSE_BUTTON_FOUR : GHOSTTY_MOUSE_BUTTON_FIVE, 0);
        if (ghostty_mouse_encoder_encode(engine.mouseEncoder, engine.mouseEvent, data, sizeof(data), &length)
            != GHOSTTY_SUCCESS || length == 0) return true;
    } else {
        GhosttyTerminalScreen screen = GHOSTTY_TERMINAL_SCREEN_PRIMARY;
        ghostty_terminal_get(engine.terminal, GHOSTTY_TERMINAL_DATA_ACTIVE_SCREEN, &screen);
        if (screen != GHOSTTY_TERMINAL_SCREEN_ALTERNATE) return false;

        bool alternateScroll = false;
        ghostty_terminal_mode_get(engine.terminal, GHOSTTY_MODE_ALT_SCROLL, &alternateScroll);
        if (!alternateScroll) return false;

        bool applicationCursor = false;
        ghostty_terminal_mode_get(engine.terminal, GHOSTTY_MODE_DECCKM, &applicationCursor);
        data[0] = '\x1b';
        data[1] = applicationCursor ? 'O' : '[';
        data[2] = lines < 0 ? 'A' : 'B';
        length = 3;
    }

    const int visibleRows = engine.mouseSize.screen_height / engine.mouseSize.cell_height;
    const int ticks = std::abs(std::clamp(lines, -visibleRows, visibleRows));
    std::string input;
    input.reserve(length * ticks);
    for (int tick = 0; tick < ticks; ++tick) input.append(data, length);
    write_pty(engine.terminal, &engine.master, reinterpret_cast<const uint8_t*>(input.data()), input.size());
    return true;
}

static bool viewport_cell(GhosttyTerminal terminal, uint16_t column, uint32_t row, GhosttyGridRef& cell) {
    cell.size = sizeof(cell);
    GhosttyPoint point{};
    point.tag = GHOSTTY_POINT_TAG_VIEWPORT;
    point.value.coordinate = {column, row};
    return ghostty_terminal_grid_ref(terminal, point, &cell) == GHOSTTY_SUCCESS;
}

static bool screen_cell(GhosttyTerminal terminal, const GhosttyGridRef& ref, GhosttyPointCoordinate& pos) {
    return ghostty_terminal_point_from_grid_ref(terminal, &ref, GHOSTTY_POINT_TAG_SCREEN, &pos) == GHOSTTY_SUCCESS;
}

// A frozen screen has no VT. Its immutable grid supplies one UTF-16 unit
// per cell since all supported box-drawing glyphs are in the BMP.
extern "C" JNIEXPORT jintArray JNICALL Java_dev_local_ghostterm_vt_FrozenPane_bounds(
    JNIEnv* env, jobject, jcharArray grid, jint columns, jint x, jint y
) {
    if (!grid || columns <= 0 || columns > UINT16_MAX || x < 0 || x >= columns || y < 0) return nullptr;
    const jsize count = env->GetArrayLength(grid);
    if (count <= 0 || count % columns) return nullptr;
    const uint64_t rows = static_cast<uint64_t>(count) / static_cast<uint64_t>(columns);
    if (rows == 0 || rows > UINT32_MAX || static_cast<uint64_t>(y) >= rows) return nullptr;
    auto* cells = env->GetCharArrayElements(grid, nullptr);
    if (!cells) return nullptr;
    auto pane = terminal_selection::Pane::frozen(cells, static_cast<uint16_t>(columns),
                                                static_cast<uint32_t>(rows),
                                                {static_cast<uint16_t>(x), static_cast<uint32_t>(y)});
    env->ReleaseCharArrayElements(grid, cells, JNI_ABORT);
    if (!pane) return nullptr;
    const jint bounds[] = {pane->left, static_cast<jint>(pane->top), pane->right, static_cast<jint>(pane->bottom)};
    auto result = env->NewIntArray(4);
    if (result) env->SetIntArrayRegion(result, 0, 4, bounds);
    return result;
}

// Shared by Reader and the live VT path: inclusive spans clipped to both axes.
// Returns triples [row, firstColumn, lastColumn] in the caller's row coordinates,
// or null when the arguments are invalid. An empty array means the range lies
// outside the pane.
extern "C" JNIEXPORT jintArray JNICALL Java_dev_local_ghostterm_vt_FrozenPane_rowSpans(
    JNIEnv* env, jobject, jint columns, jint startColumn, jint startRow, jint endColumn, jint endRow,
    jint left, jint top, jint right, jint bottom, jboolean clipsColumns
) {
    if (columns <= 0 || columns > UINT16_MAX ||
        startColumn < 0 || startColumn >= columns || endColumn < 0 || endColumn >= columns ||
        startRow < 0 || endRow < 0 || left < 0 || top < 0 ||
        right < left || right >= columns || bottom < top) return nullptr;
    // Every returned span becomes three jint entries. Compute the span count in
    // 64 bits before rowSpans allocates it, so a huge row range cannot overflow
    // the jsize cast or the row loop.
    const uint64_t firstRow = std::max<uint64_t>(std::min(startRow, endRow), top);
    const uint64_t lastRow = std::min<uint64_t>(std::max(startRow, endRow), bottom);
    if (lastRow >= firstRow && lastRow - firstRow + 1 > static_cast<uint64_t>(INT32_MAX) / 3) return nullptr;
    terminal_selection::Pane pane{
        static_cast<uint16_t>(left), static_cast<uint16_t>(right),
        static_cast<uint32_t>(top), static_cast<uint32_t>(bottom), clipsColumns != JNI_FALSE};
    const auto spans = terminal_selection::rowSpans(
        static_cast<uint16_t>(columns), static_cast<uint16_t>(startColumn), static_cast<uint32_t>(startRow),
        static_cast<uint16_t>(endColumn), static_cast<uint32_t>(endRow), &pane);
    auto result = env->NewIntArray(static_cast<jsize>(spans.size() * 3));
    if (!result) return nullptr;
    for (size_t i = 0; i < spans.size(); ++i) {
        const jint triple[] = {static_cast<jint>(spans[i].row), spans[i].start, spans[i].end};
        env->SetIntArrayRegion(result, static_cast<jsize>(i * 3), 3, triple);
    }
    return result;
}

// Gesture edits. Operations are fixed: 0 Begin, 1 MoveStart, 2 MoveEnd, 3 Clear.
// Nothing on the engine changes unless the whole edit succeeds.
extern "C" JNIEXPORT jboolean JNICALL JNI(selectCell)(
    JNIEnv*, jobject, jlong handle, jint col, jint row, jint operation
) {
    if (operation < 0 || operation > 3) return false;
    auto& engine = *reinterpret_cast<Engine*>(handle);
    auto term = engine.terminal;
    if (operation == 3) {
        if (!set_selection(engine, nullptr)) return false;
        engine.pane.reset();
        engine.automaticCommand = false;
        return true;
    }
    GhosttySelection selection{};
    selection.size = sizeof(selection);
    GhosttyGridRef cell{};
    if (!viewport_cell(term, col, row, cell)) return false;
    if (operation == 0) {
        std::optional<terminal_selection::Pane> pane;
        const bool command = terminal_selection::begin(term, cell, selection, pane);
        if (!set_selection(engine, &selection)) return false;
        engine.pane = pane;
        engine.automaticCommand = command;
        return true;
    }
    if (ghostty_terminal_get(term, GHOSTTY_TERMINAL_DATA_SELECTION, &selection) != GHOSTTY_SUCCESS) return false;
    if (engine.pane && !engine.pane->clamp(term, cell)) return false;
    (operation == 1 ? selection.start : selection.end) = cell;
    if (!set_selection(engine, &selection)) return false;
    engine.automaticCommand = false;
    return true;
}

// Manual column limits for the active selection. `left` and `right` are inclusive
// cell columns. Rejected input leaves the selection, pane and automatic command
// exactly as they were.
extern "C" JNIEXPORT jboolean JNICALL JNI(adjustBounds)(
    JNIEnv*, jobject, jlong handle, jint left, jint right
) {
    auto& engine = *reinterpret_cast<Engine*>(handle);
    auto term = engine.terminal;
    uint16_t columns = 0;
    GhosttySelection active{};
    active.size = sizeof(active);
    if (ghostty_terminal_get(term, GHOSTTY_TERMINAL_DATA_COLS, &columns) != GHOSTTY_SUCCESS ||
        !columns || left < 0 || right < left || right >= columns ||
        ghostty_terminal_get(term, GHOSTTY_TERMINAL_DATA_SELECTION, &active) != GHOSTTY_SUCCESS)
        return false;
    std::optional<terminal_selection::Pane> pane = engine.pane;
    if (!pane) {
        // An unframed selection can span scrollback. Leave its rows unbounded
        // instead of clamping them to the viewport; clamp() still checks every
        // row against the grid.
        pane = terminal_selection::Pane{0, static_cast<uint16_t>(columns - 1), 0, UINT32_MAX, false};
    }
    pane->left = static_cast<uint16_t>(left);
    pane->right = static_cast<uint16_t>(right);
    pane->clipsColumns = pane->left > 0 || pane->right + 1 < columns;
    if (!pane->clamp(term, active.start) || !pane->clamp(term, active.end)) return false;
    if (!set_selection(engine, &active)) return false;
    engine.pane = pane;
    engine.automaticCommand = false;
    return true;
}

extern "C" JNIEXPORT jbyteArray JNICALL Java_dev_local_ghostterm_runtime_HistoryNative_history(JNIEnv* env, jobject, jlong handle, jboolean before) {
    auto& engine = *reinterpret_cast<Engine*>(handle);
    const auto text = terminal_selection::outside_viewport(engine.terminal, before);
    auto result = env->NewByteArray(text.size());
    if (result && !text.empty()) env->SetByteArrayRegion(result, 0, text.size(), reinterpret_cast<const jbyte*>(text.data()));
    return result;
}

// Ask a connected TUI to repaint without resetting the parser or sending input.
extern "C" JNIEXPORT void JNICALL Java_dev_local_ghostterm_runtime_HistoryNative_redraw(JNIEnv*, jobject, jlong handle) {
    auto& engine = *reinterpret_cast<Engine*>(handle);
    jiggle(engine);
    GhosttyTerminalScrollViewport bottom{};
    bottom.tag = GHOSTTY_SCROLL_VIEWPORT_BOTTOM;
    ghostty_terminal_scroll_viewport(engine.terminal, bottom);
}

extern "C" JNIEXPORT jbyteArray JNICALL JNI(selectionText)(JNIEnv* env, jobject, jlong handle) {
    auto& engine = *reinterpret_cast<Engine*>(handle);
    auto text = terminal_selection::text(engine.terminal, engine.automaticCommand, engine.pane);
    auto result = env->NewByteArray(text.size());
    if (result && !text.empty()) env->SetByteArrayRegion(result, 0, text.size(), reinterpret_cast<const jbyte*>(text.data()));
    return result;
}

extern "C" JNIEXPORT jboolean JNICALL JNI(selectRange)(
    JNIEnv*, jobject, jlong handle, jint start_col, jint start_row, jint end_col, jint end_row
) {
    auto& engine = *reinterpret_cast<Engine*>(handle);
    GhosttySelection selection{};
    selection.size = sizeof(selection);
    if (!viewport_cell(engine.terminal, start_col, start_row, selection.start) ||
        !viewport_cell(engine.terminal, end_col, end_row, selection.end)) return false;
    // Printed links enter through selectRange instead of a line-selection gesture.
    auto pane = terminal_selection::Pane::containing(engine.terminal, selection.start);
    if (pane && !pane->clamp(engine.terminal, selection.end)) return false;
    if (!set_selection(engine, &selection)) return false;
    engine.automaticCommand = false;
    engine.pane = pane;
    return true;
}

extern "C" JNIEXPORT jint JNICALL JNI(reap)(JNIEnv*, jobject, jint fd, jint pid, jboolean stop) {
    close(fd);
    int status = 0;
    if (stop) {
        if (kill(-pid, SIGKILL) < 0 && errno == ESRCH) kill(pid, SIGKILL);
    }
    pid_t result = 0;
    for (int attempt = 0; attempt < 20 && result == 0; ++attempt) {
        do { result = waitpid(pid, &status, WNOHANG); } while (result < 0 && errno == EINTR);
        if (result == 0) usleep(10000);
    }
    if (result == 0) {
        kill(-pid, SIGKILL);
        kill(pid, SIGKILL);
        do { result = waitpid(pid, &status, 0); } while (result < 0 && errno == EINTR);
    }
    if (result < 0) return 125;
    if (WIFSIGNALED(status)) return 128 + WTERMSIG(status);
    return WEXITSTATUS(status);
}

static jchar channel(GhosttyColorRgb color) {
    return static_cast<jchar>((color.r << 8) | color.g);
}

static void color(std::vector<jchar>& output, GhosttyColorRgb value) {
    output.push_back(channel(value));
    output.push_back(value.b);
}

static bool local_history(Engine& engine, GhosttyTerminalScrollbar& bar) {
    GhosttyTerminalScreen screen = GHOSTTY_TERMINAL_SCREEN_ALTERNATE;
    return ghostty_terminal_get(engine.terminal, GHOSTTY_TERMINAL_DATA_ACTIVE_SCREEN, &screen) == GHOSTTY_SUCCESS &&
        screen == GHOSTTY_TERMINAL_SCREEN_PRIMARY && !mouse_tracking(engine) &&
        ghostty_terminal_get(engine.terminal, GHOSTTY_TERMINAL_DATA_SCROLLBAR, &bar) == GHOSTTY_SUCCESS &&
        bar.total >= bar.len && bar.offset <= bar.total - bar.len && bar.total <= INT32_MAX;
}

static void number32(std::vector<jchar>& output, uint32_t value) {
    output.push_back(value >> 16);
    output.push_back(value & 0xffff);
}

static bool rgb_equal(GhosttyColorRgb a, GhosttyColorRgb b) {
    return a.r == b.r && a.g == b.g && a.b == b.b;
}

static constexpr jchar FRAME_FLAG_DIRTY_DELTA = 1;
static constexpr jchar FRAME_FLAG_CLEAN = 2;
static constexpr jchar ROW_FLAG_DIRTY = 4;
static constexpr jchar ROW_FLAG_REUSE_INDEX = 8;

static_assert(sizeof(jchar) == sizeof(uint16_t), "jchar must match uint16_t for row hashing");

static void append_codepoint(std::vector<jchar>& output, uint32_t point) {
    if (point <= 0xffff) {
        output.push_back(static_cast<jchar>(point));
    } else {
        point -= 0x10000;
        output.push_back(static_cast<jchar>(0xd800 + (point >> 10)));
        output.push_back(static_cast<jchar>(0xdc00 + (point & 0x3ff)));
    }
}

// Make one cell's text readable on the light theme. Runs after reverse video, on the colours as drawn.
static void keep_readable(
    Engine& engine, uint32_t codepoint, bool painted, GhosttyColorRgb& fg, GhosttyColorRgb bg, jchar& style
) {
    static constexpr jchar invisible = 1 << 4, faint = 1 << 5;
    // A program hides text by painting it in its own background colour. Leave that hidden.
    if ((style & invisible) || (painted && rgb_equal(fg, bg)) || text_contrast::fills(codepoint)) return;
    auto goal = text_contrast::draws_line(codepoint) ? text_contrast::Goal::Line : text_contrast::Goal::Text;
    if (style & faint) {
        // Fading readable text would undo the work, so send the faded colour itself.
        fg = text_contrast::dimmed(fg, bg);
        style &= ~faint;
        if (goal == text_contrast::Goal::Text) goal = text_contrast::Goal::Dim;
    }
    fg = engine.contrast.readable(fg, bg, goal);
}

static inline void encode_cell(
    Engine& engine,
    std::vector<jchar>& output,
    std::vector<PendingRowLink>& pending_links,
    frame_delta::RowHasher& hasher,
    std::array<uint8_t, 8192>& uri_buffer,
    std::vector<uint32_t>& points,
    uint32_t row,
    int column,
    bool row_has_links,
    GhosttyColorRgb fg,
    GhosttyColorRgb bg,
    bool selected,
    bool spansKnown,
    bool rowSelected,
    const GhosttyRenderStateRowSelection& range,
    const std::vector<terminal_selection::RowSpan>& selectionSpans,
    size_t spanIndex,
    bool rowHasSpan,
    bool viewportMapped,
    uint32_t screenRow,
    bool& previousSelected,
    bool& previousWideHead
) {
    GhosttyCell raw{};
    auto wide = GHOSTTY_CELL_WIDE_NARROW;
    bool has_styling = true;
    bool has_text = true;
    auto content_tag = GHOSTTY_CELL_CONTENT_CODEPOINT_GRAPHEME;
    uint32_t codepoint = 0;
    bool has_link = false;
    const bool have_raw = ghostty_render_state_row_cells_get(
        engine.cells, GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_RAW, &raw) == GHOSTTY_SUCCESS;
    if (have_raw) {
        static constexpr GhosttyCellData keys_with_link[] = {
            GHOSTTY_CELL_DATA_WIDE,
            GHOSTTY_CELL_DATA_HAS_STYLING,
            GHOSTTY_CELL_DATA_HAS_TEXT,
            GHOSTTY_CELL_DATA_CONTENT_TAG,
            GHOSTTY_CELL_DATA_CODEPOINT,
            GHOSTTY_CELL_DATA_HAS_HYPERLINK,
        };
        static constexpr GhosttyCellData keys_plain[] = {
            GHOSTTY_CELL_DATA_WIDE,
            GHOSTTY_CELL_DATA_HAS_STYLING,
            GHOSTTY_CELL_DATA_HAS_TEXT,
            GHOSTTY_CELL_DATA_CONTENT_TAG,
            GHOSTTY_CELL_DATA_CODEPOINT,
        };
        if (row_has_links) {
            void* vals[] = {&wide, &has_styling, &has_text, &content_tag, &codepoint, &has_link};
            ghostty_cell_get_multi(raw, 6, keys_with_link, vals, nullptr);
        } else {
            void* vals[] = {&wide, &has_styling, &has_text, &content_tag, &codepoint};
            ghostty_cell_get_multi(raw, 5, keys_plain, vals, nullptr);
        }
    }
    auto cell_fg = fg;
    auto cell_bg = bg;
    jchar style_bits = 0;
    bool painted = false;
    if (has_styling) {
        GhosttyColorRgb resolved{};
        if (ghostty_render_state_row_cells_get(engine.cells, GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_FG_COLOR, &resolved) == GHOSTTY_SUCCESS) cell_fg = resolved;
        if (ghostty_render_state_row_cells_get(engine.cells, GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_BG_COLOR, &resolved) == GHOSTTY_SUCCESS) {
            cell_bg = resolved;
            painted = true;
        }
        GhosttyStyle style{};
        style.size = sizeof(style);
        ghostty_render_state_row_cells_get(engine.cells, GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_STYLE, &style);
        if (style.inverse) std::swap(cell_fg, cell_bg);
        style_bits = static_cast<jchar>(style.bold | (style.italic << 1) | ((style.underline != 0) << 2) |
            (style.strikethrough << 3) | (style.invisible << 4) | (style.faint << 5));
    } else if (content_tag == GHOSTTY_CELL_CONTENT_BG_COLOR_PALETTE ||
               content_tag == GHOSTTY_CELL_CONTENT_BG_COLOR_RGB) {
        GhosttyColorRgb resolved{};
        if (ghostty_render_state_row_cells_get(engine.cells, GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_BG_COLOR, &resolved) == GHOSTTY_SUCCESS) cell_bg = resolved;
    }
    if (engine.light && has_text) keep_readable(engine, codepoint, painted, cell_fg, cell_bg, style_bits);
    if (selected) {
        bool inSelection;
        if (spansKnown) {
            // The computed spans are authoritative. A computed empty list
            // paints nothing; only a missing mapping uses the pane rectangle.
            inSelection = rowHasSpan &&
                column >= selectionSpans[spanIndex].start && column <= selectionSpans[spanIndex].end;
        } else {
            inSelection = rowSelected && column >= range.start_x && column <= range.end_x;
            if (inSelection && engine.pane) {
                // The renderer already limits rows to the selected anchors. Always enforce
                // horizontal walls, even when screen coordinates are unavailable.
                inSelection = (!viewportMapped ||
                    (screenRow >= engine.pane->top && screenRow <= engine.pane->bottom)) &&
                    column >= engine.pane->left && column <= engine.pane->right;
            }
        }
        // Keep a selected wide glyph's spacer tail highlighted, like FrozenScreen,
        // without crossing the pane walls.
        if (!inSelection && previousSelected && previousWideHead &&
            wide == GHOSTTY_CELL_WIDE_SPACER_TAIL &&
            (!engine.pane || !engine.pane->clipsColumns ||
             (column >= engine.pane->left && column <= engine.pane->right)))
            inSelection = true;
        previousSelected = inSelection;
        previousWideHead = wide == GHOSTTY_CELL_WIDE_WIDE;
        if (inSelection) {
            cell_bg = {0x32, 0x65, 0x59};
            cell_fg = {0xff, 0xff, 0xff};
        }
    }
    color(output, cell_fg);
    color(output, cell_bg);
    output.push_back(style_bits);
    const jchar span = static_cast<jchar>(
        wide == GHOSTTY_CELL_WIDE_SPACER_TAIL ? 0 : wide == GHOSTTY_CELL_WIDE_WIDE ? 2 : 1);
    output.push_back(span);
    const size_t link_slot = output.size();
    output.push_back(0);
    GhosttyGridRef cell{};
    size_t uri_length = 0;
    if (has_link) {
        size_t fetched = 0;
        if (viewport_cell(engine.terminal, column, row, cell) &&
            ghostty_grid_ref_hyperlink_uri(&cell, uri_buffer.data(), uri_buffer.size(), &fetched) == GHOSTTY_SUCCESS &&
            fetched > 0) {
            uri_length = fetched;
            pending_links.push_back({link_slot, std::string(reinterpret_cast<const char*>(uri_buffer.data()), fetched)});
        }
    }
    const size_t text_len_idx = output.size();
    if (!has_text) {
        output.push_back(0);
    } else if (content_tag == GHOSTTY_CELL_CONTENT_CODEPOINT) {
        if (codepoint == 0) {
            output.push_back(0);
        } else if (codepoint <= 0xffff) {
            output.push_back(1);
            output.push_back(static_cast<jchar>(codepoint));
        } else {
            output.push_back(2);
            append_codepoint(output, codepoint);
        }
    } else {
        uint32_t count = 0;
        ghostty_render_state_row_cells_get(engine.cells, GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_GRAPHEMES_LEN, &count);
        output.push_back(0);
        if (count > 0 && count < 32768) {
            points.resize(count);
            ghostty_render_state_row_cells_get(engine.cells, GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_GRAPHEMES_BUF, points.data());
            for (auto point : points) append_codepoint(output, point);
            output[text_len_idx] = static_cast<jchar>(output.size() - text_len_idx - 1);
        }
    }
    const size_t text_len = output.size() - text_len_idx - 1;
    const uint16_t* text_ptr = text_len > 0 ? output.data() + text_len_idx + 1 : nullptr;
    hasher.feed_cell(
        cell_fg.r, cell_fg.g, cell_fg.b,
        cell_bg.r, cell_bg.g, cell_bg.b,
        style_bits, span,
        text_ptr, text_len,
        uri_length > 0 ? uri_buffer.data() : nullptr, uri_length);
}

static void commit_row_links(
    std::vector<jchar>& output,
    std::vector<jchar>& link_table,
    std::unordered_map<std::string, jchar>& link_ids,
    const std::vector<PendingRowLink>& pending_links
) {
    for (const auto& pending : pending_links) {
        auto [link, added] = link_ids.try_emplace(pending.uri, static_cast<jchar>(link_ids.size() + 1));
        output[pending.slot] = link->second;
        if (added) {
            ++link_table.front();
            link_table.push_back(static_cast<jchar>(pending.uri.size()));
            for (unsigned char byte : pending.uri) {
                link_table.push_back(static_cast<jchar>(byte));
            }
        }
    }
}

// Encodes a live, dirty-delta, clean, or displacement frame.
// - displacement != 0 without FRAME_FLAG_DIRTY_DELTA: HistoryNative_move packet; row y inherits y + displacement.
// - FRAME_FLAG_CLEAN: viewport unchanged; zero row payloads follow.
// - FRAME_FLAG_DIRTY_DELTA: rows with ROW_FLAG_DIRTY carry cell payloads; rows with ROW_FLAG_REUSE_INDEX
//   follow with a 16-bit source row index; all other rows reuse previous[row + displacement].
// - Link table is appended at the tail (referenced by link_table_offset) to avoid memmove.
static jbyteArray encode_frame(
    JNIEnv* env, Engine& engine, int previous_offset = -1, bool allow_delta = false,
    bool track_dirty = false, bool preserve_last_frame = false
) {
    if (ghostty_render_state_update(engine.render, engine.terminal) != GHOSTTY_SUCCESS) {
        engine.last_frame.valid = false;
        return nullptr;
    }
    GhosttyRenderStateColors colors{};
    colors.size = sizeof(colors);
    ghostty_render_state_colors_get(engine.render, &colors);
    const GhosttyColorRgb fg = colors.foreground;
    const GhosttyColorRgb bg = colors.background;

    uint16_t columns = 0, rows = 0, x = 0, y = 0;
    bool visible = false, has_cursor = false, cursor_blinking = false;
    auto cursor_style = GHOSTTY_RENDER_STATE_CURSOR_VISUAL_STYLE_BLOCK;
    auto global_dirty = GHOSTTY_RENDER_STATE_DIRTY_FULL;
    static constexpr GhosttyRenderStateData state_keys[] = {
        GHOSTTY_RENDER_STATE_DATA_COLS,
        GHOSTTY_RENDER_STATE_DATA_ROWS,
        GHOSTTY_RENDER_STATE_DATA_CURSOR_VISIBLE,
        GHOSTTY_RENDER_STATE_DATA_CURSOR_VIEWPORT_HAS_VALUE,
        GHOSTTY_RENDER_STATE_DATA_CURSOR_VISUAL_STYLE,
        GHOSTTY_RENDER_STATE_DATA_CURSOR_BLINKING,
        GHOSTTY_RENDER_STATE_DATA_DIRTY,
    };
    void* state_vals[] = {
        &columns, &rows, &visible, &has_cursor, &cursor_style, &cursor_blinking, &global_dirty,
    };
    ghostty_render_state_get_multi(engine.render, 7, state_keys, state_vals, nullptr);
    if (has_cursor && visible) {
        bool wide_tail = false;
        static constexpr GhosttyRenderStateData cursor_keys[] = {
            GHOSTTY_RENDER_STATE_DATA_CURSOR_VIEWPORT_X,
            GHOSTTY_RENDER_STATE_DATA_CURSOR_VIEWPORT_Y,
            GHOSTTY_RENDER_STATE_DATA_CURSOR_VIEWPORT_WIDE_TAIL,
        };
        void* cursor_vals[] = {&x, &y, &wide_tail};
        ghostty_render_state_get_multi(engine.render, 3, cursor_keys, cursor_vals, nullptr);
        if (wide_tail && x > 0) --x;
    } else {
        x = y = UINT16_MAX;
    }

    GhosttyTerminalScreen screen = GHOSTTY_TERMINAL_SCREEN_ALTERNATE;
    const bool primary = ghostty_terminal_get(engine.terminal, GHOSTTY_TERMINAL_DATA_ACTIVE_SCREEN, &screen) == GHOSTTY_SUCCESS &&
        screen == GHOSTTY_TERMINAL_SCREEN_PRIMARY;
    const bool mouse = mouse_tracking(engine);
    GhosttyTerminalScrollbar bar{};
    const bool local = primary && !mouse &&
        ghostty_terminal_get(engine.terminal, GHOSTTY_TERMINAL_DATA_SCROLLBAR, &bar) == GHOSTTY_SUCCESS &&
        bar.total >= bar.len && bar.offset <= bar.total - bar.len && bar.total <= INT32_MAX;
    if (local) engine.anchor.follow(engine.terminal, engine.generation, rows);
    const uint64_t origin = engine.anchor.origin();
    const uint64_t position = local ? origin + bar.offset : 0;
    // Negative offsets distinguish wheel input (-2) from alternate-screen keys (-1).
    const uint32_t unavailable = !local && mouse ? UINT32_MAX - 1 : UINT32_MAX;
    int displacement = local && previous_offset >= 0 ? static_cast<int>(bar.offset) - previous_offset : 0;
    if (std::abs(displacement) >= rows) displacement = 0;

    GhosttySelection selection{};
    selection.size = sizeof(selection);
    const bool selected = ghostty_terminal_get(engine.terminal, GHOSTTY_TERMINAL_DATA_SELECTION, &selection) == GHOSTTY_SUCCESS;
    // Map viewport row 0 to its screen row when a selection is active.
    bool viewportMapped = false;
    uint32_t viewportTop = 0;
    if (selected && rows) {
        GhosttyGridRef firstViewport{};
        GhosttyPointCoordinate firstScreen{};
        viewportMapped = viewport_cell(engine.terminal, 0, 0, firstViewport) &&
            screen_cell(engine.terminal, firstViewport, firstScreen);
        if (viewportMapped) viewportTop = firstScreen.y;
    }

    const auto& prev = engine.last_frame;
    const bool same_colors = rgb_equal(fg, prev.fg) && rgb_equal(bg, prev.bg) &&
        colors.cursor_has_value == prev.cursor_has_value &&
        (!colors.cursor_has_value || rgb_equal(colors.cursor, prev.cursor)) &&
        std::memcmp(colors.palette, prev.palette, sizeof(colors.palette)) == 0;
    const bool same_frame_compat = allow_delta && previous_offset < 0 && prev.valid &&
        columns == prev.columns && rows == prev.rows &&
        prev.row_hashes.size() == rows &&
        rgb_equal(bg, prev.bg) &&
        engine.light == prev.light &&
        primary == prev.primary &&
        selected == prev.selected &&
        engine.selection_generation == prev.selection_generation;
    if (previous_offset < 0 && same_frame_compat && local && prev.local) {
        displacement = frame_delta::compute_live_displacement(prev.position, position, rows);
    }
    const bool can_skip_clean_rows = same_frame_compat &&
        displacement == 0 &&
        global_dirty != GHOSTTY_RENDER_STATE_DIRTY_FULL &&
        same_colors &&
        local == prev.local &&
        (local ? position == prev.position : unavailable == prev.unavailable) &&
        (!selected || (viewportMapped == prev.viewport_mapped && viewportTop == prev.viewport_top));
    const bool is_clean = can_skip_clean_rows && global_dirty == GHOSTTY_RENDER_STATE_DIRTY_FALSE;
    const bool is_dirty_delta = same_frame_compat && !is_clean;
    const jchar frame_flags = is_clean ? FRAME_FLAG_CLEAN : (is_dirty_delta ? FRAME_FLAG_DIRTY_DELTA : 0);

    auto& output = engine.frame_output;
    output.clear();
    if (!is_clean) {
        const size_t expected_rows = is_dirty_delta
            ? std::max<size_t>(4, static_cast<size_t>(std::abs(displacement)) + 1)
            : (displacement == 0 ? rows : static_cast<size_t>(std::abs(displacement)));
        const size_t reserve_size = 31 + rows * 2 + expected_rows * columns * 9;
        if (output.capacity() < reserve_size) output.reserve(reserve_size);
    }
    output.insert(output.end(), {columns, rows, x, y, static_cast<jchar>(cursor_style), static_cast<jchar>(cursor_blinking)});
    color(output, bg);
    for (const auto* ref : {&selection.start, &selection.end}) {
        GhosttyPointCoordinate coord{};
        const bool shown = selected && ghostty_terminal_point_from_grid_ref(engine.terminal, ref,
            GHOSTTY_POINT_TAG_VIEWPORT, &coord) == GHOSTTY_SUCCESS;
        output.push_back(shown ? coord.x : UINT16_MAX);
        output.push_back(shown ? coord.y : UINT16_MAX);
    }
    output.push_back(selected);
    output.push_back(selected && engine.pane ? engine.pane->left : UINT16_MAX);
    output.push_back(selected && engine.pane ? engine.pane->right : UINT16_MAX);
    number32(output, local ? bar.offset : unavailable);
    number32(output, local ? bar.total - bar.len : 0);
    number32(output, engine.generation >> 32);
    number32(output, static_cast<uint32_t>(engine.generation));
    number32(output, origin >> 32);
    number32(output, static_cast<uint32_t>(origin));
    output.push_back(static_cast<jchar>(displacement));
    output.push_back(frame_flags);
    const size_t link_offset_idx = output.size();
    output.push_back(0);
    output.push_back(0);

    if (is_clean) {
        auto result = env->NewByteArray(static_cast<jsize>(output.size() * sizeof(jchar)));
        if (result) {
            env->SetByteArrayRegion(result, 0, static_cast<jsize>(output.size() * sizeof(jchar)),
                reinterpret_cast<const jbyte*>(output.data()));
        } else {
            engine.last_frame.valid = false;
        }
        return result;
    }

    auto& link_table = engine.frame_links;
    link_table.clear();
    link_table.push_back(0);
    auto& link_ids = engine.frame_link_ids;
    link_ids.clear();
    auto& row_hashes = engine.frame_row_hashes;
    row_hashes.clear();
    if (track_dirty) row_hashes.reserve(rows);
    auto& pending_links = engine.row_pending_links;
    std::array<uint8_t, 8192> uri_buffer;

    // Spans cover only the visible rows, with the selection's own partial
    // endpoints kept while their row stays inside the viewport.
    std::vector<terminal_selection::RowSpan> selectionSpans;
    bool spansKnown = false;
    if (selected && engine.pane && viewportMapped && columns) {
        GhosttyPointCoordinate start{}, end{};
        if (screen_cell(engine.terminal, selection.start, start) &&
            screen_cell(engine.terminal, selection.end, end)) {
            if (end.y < start.y || (end.y == start.y && end.x < start.x)) std::swap(start, end);
            const uint64_t lastVisible = std::min<uint64_t>(
                end.y, static_cast<uint64_t>(viewportTop) + rows - 1);
            const uint32_t firstRow = static_cast<uint32_t>(std::max<uint64_t>(start.y, viewportTop));
            if (lastVisible >= firstRow) {
                const auto lastRow = static_cast<uint32_t>(lastVisible);
                const uint16_t startColumn = firstRow == start.y ? start.x : 0;
                const uint16_t endColumn = lastRow == end.y ? end.x : static_cast<uint16_t>(columns - 1);
                selectionSpans = terminal_selection::rowSpans(
                    columns, startColumn, firstRow, endColumn, lastRow, &*engine.pane);
            }
            spansKnown = true;
        }
    }

    size_t spanIndex = 0;
    ghostty_render_state_get(engine.render, GHOSTTY_RENDER_STATE_DATA_ROW_ITERATOR, &engine.rows);
    auto& points = engine.frame_points;
    uint32_t row = 0;
    while (ghostty_render_state_row_iterator_next(engine.rows)) {
        GhosttyRow raw_row{};
        bool row_dirty = true;
        static constexpr GhosttyRenderStateRowData row_keys[] = {
            GHOSTTY_RENDER_STATE_ROW_DATA_RAW,
            GHOSTTY_RENDER_STATE_ROW_DATA_DIRTY,
        };
        void* row_vals[] = {&raw_row, &row_dirty};
        bool have_row = ghostty_render_state_row_get_multi(engine.rows, 2, row_keys, row_vals, nullptr) == GHOSTTY_SUCCESS;
        bool wraps = false, continued = false, row_has_links = false;
        if (!have_row) {
            GhosttyGridRef first_cell{};
            have_row = viewport_cell(engine.terminal, 0, row, first_cell) &&
                ghostty_grid_ref_row(&first_cell, &raw_row) == GHOSTTY_SUCCESS;
            row_dirty = true;
        }
        if (have_row) {
            static constexpr GhosttyRowData rkeys[] = {
                GHOSTTY_ROW_DATA_WRAP,
                GHOSTTY_ROW_DATA_WRAP_CONTINUATION,
                GHOSTTY_ROW_DATA_HYPERLINK,
            };
            void* rvals[] = {&wraps, &continued, &row_has_links};
            ghostty_row_get_multi(raw_row, 3, rkeys, rvals, nullptr);
        }
        const jchar base_row_meta = static_cast<jchar>((wraps ? 1 : 0) | (continued ? 2 : 0));
        const bool skip_clean = can_skip_clean_rows && !row_dirty && row < prev.row_hashes.size();
        const int source = static_cast<int>(row) + displacement;
        const bool skip_history = !is_dirty_delta && displacement != 0 && source >= 0 && source < rows;
        if (skip_clean) {
            output.push_back(base_row_meta);
            if (track_dirty) row_hashes.push_back(prev.row_hashes[row]);
            ++row;
            continue;
        }
        if (skip_history) {
            output.push_back(base_row_meta);
            ++row;
            continue;
        }

        const size_t row_meta_idx = output.size();
        output.push_back(base_row_meta);
        const size_t row_cells_start = output.size();
        frame_delta::RowHasher hasher;
        pending_links.clear();

        ghostty_render_state_row_get(engine.rows, GHOSTTY_RENDER_STATE_ROW_DATA_CELLS, &engine.cells);
        GhosttyRenderStateRowSelection range{};
        range.size = sizeof(range);
        const bool rowSelected = selected && !spansKnown &&
            ghostty_render_state_row_get(engine.rows, GHOSTTY_RENDER_STATE_ROW_DATA_SELECTION, &range) == GHOSTTY_SUCCESS;
        const uint32_t screenRow = viewportMapped ? viewportTop + row : 0;
        while (spanIndex < selectionSpans.size() && selectionSpans[spanIndex].row < screenRow) ++spanIndex;
        const bool rowHasSpan = spanIndex < selectionSpans.size() && selectionSpans[spanIndex].row == screenRow;
        int column = -1;
        bool previousSelected = false, previousWideHead = false;
        while (ghostty_render_state_row_cells_next(engine.cells)) {
            ++column;
            encode_cell(
                engine, output, pending_links, hasher, uri_buffer, points,
                row, column, row_has_links, fg, bg, selected, spansKnown, rowSelected,
                range, selectionSpans, spanIndex, rowHasSpan, viewportMapped, screenRow,
                previousSelected, previousWideHead);
        }
        const frame_delta::RowHash row_hash = hasher.finish();
        if (track_dirty) row_hashes.push_back(row_hash);

        if (is_dirty_delta) {
            const auto match = frame_delta::find_matching_row(prev.row_hashes, row, displacement, row_hash);
            if (match.kind == frame_delta::RowMatch::Kind::Displaced) {
                output.resize(row_cells_start);
            } else if (match.kind == frame_delta::RowMatch::Kind::Indexed) {
                output.resize(row_cells_start);
                output[row_meta_idx] = static_cast<jchar>(base_row_meta | ROW_FLAG_REUSE_INDEX);
                output.push_back(static_cast<jchar>(match.source_row));
            } else {
                output[row_meta_idx] = static_cast<jchar>(base_row_meta | ROW_FLAG_DIRTY);
                if (!pending_links.empty()) commit_row_links(output, link_table, link_ids, pending_links);
            }
        } else if (!pending_links.empty()) {
            commit_row_links(output, link_table, link_ids, pending_links);
        }
        if (track_dirty && row_dirty) {
            const bool clean_row = false;
            ghostty_render_state_row_set(engine.rows, GHOSTTY_RENDER_STATE_ROW_OPTION_DIRTY, &clean_row);
        }
        ++row;
    }
    if (link_table.front() > 0) {
        const uint32_t link_offset = static_cast<uint32_t>(output.size());
        output[link_offset_idx] = static_cast<jchar>(link_offset >> 16);
        output[link_offset_idx + 1] = static_cast<jchar>(link_offset & 0xffff);
        output.insert(output.end(), link_table.begin(), link_table.end());
    }
    auto result = env->NewByteArray(static_cast<jsize>(output.size() * sizeof(jchar)));
    if (result) {
        env->SetByteArrayRegion(result, 0, static_cast<jsize>(output.size() * sizeof(jchar)),
            reinterpret_cast<const jbyte*>(output.data()));
    }
    if (track_dirty) {
        const auto clean_global = GHOSTTY_RENDER_STATE_DIRTY_FALSE;
        ghostty_render_state_set(engine.render, GHOSTTY_RENDER_STATE_OPTION_DIRTY, &clean_global);
        if (result && row_hashes.size() == rows) {
            auto& next = engine.last_frame;
            next.valid = true;
            next.columns = columns;
            next.rows = rows;
            next.fg = fg;
            next.bg = bg;
            next.cursor = colors.cursor;
            next.cursor_has_value = colors.cursor_has_value;
            std::memcpy(next.palette, colors.palette, sizeof(next.palette));
            next.light = engine.light;
            next.primary = primary;
            next.local = local;
            next.position = position;
            next.unavailable = unavailable;
            next.selected = selected;
            next.selection_generation = engine.selection_generation;
            next.viewport_mapped = viewportMapped;
            next.viewport_top = viewportTop;
            next.row_hashes.swap(row_hashes);
        } else {
            engine.last_frame.valid = false;
        }
    } else if (!preserve_last_frame || !result) {
        engine.last_frame.valid = false;
    }
    if (output.capacity() > 1024 * 1024) {
        output.clear();
        output.shrink_to_fit();
    }
    return result;
}

extern "C" JNIEXPORT jbyteArray JNICALL JNI(frame)(JNIEnv* env, jobject, jlong handle) {
    auto& engine = *reinterpret_cast<Engine*>(handle);
    sync_theme(engine);
    return encode_frame(env, engine, -1, false, false);
}

extern "C" JNIEXPORT jbyteArray JNICALL JNI(frameDelta)(JNIEnv* env, jobject, jlong handle, jboolean allow_delta) {
    auto& engine = *reinterpret_cast<Engine*>(handle);
    sync_theme(engine);
    return encode_frame(env, engine, -1, allow_delta != JNI_FALSE, true);
}

// Only the VT owner calls this while holding its session lock. Never reroute a
// delayed history request to scrollInput: that path can write keys to the PTY.
extern "C" JNIEXPORT jbyteArray JNICALL Java_dev_local_ghostterm_runtime_HistoryNative_move(
    JNIEnv* env, jobject, jlong handle, jlong generation, jint offset, jint lines, jboolean commit
) {
    auto& engine = *reinterpret_cast<Engine*>(handle);
    GhosttyTerminalScrollbar bar{};
    if (lines == 0 || engine.generation != static_cast<uint64_t>(generation) ||
        !local_history(engine, bar) || bar.offset != static_cast<uint64_t>(offset)) return nullptr;
    GhosttyTerminalScrollViewport scroll{};
    scroll.tag = GHOSTTY_SCROLL_VIEWPORT_DELTA;
    scroll.value.delta = lines;
    ghostty_terminal_scroll_viewport(engine.terminal, scroll);
    const bool preserve_last = commit == JNI_FALSE;
    auto result = encode_frame(env, engine, offset, false, false, preserve_last);
    if (!commit || !result) {
        // Restore the live tail as a live tail so new output continues to follow it.
        scroll.tag = bar.offset + bar.len == bar.total ? GHOSTTY_SCROLL_VIEWPORT_BOTTOM : GHOSTTY_SCROLL_VIEWPORT_ROW;
        scroll.value.row = bar.offset;
        ghostty_terminal_scroll_viewport(engine.terminal, scroll);
        if (preserve_last) {
            // Preview updated engine.render at the temporary viewport; force the next live
            // frameDelta to hash rows against the preserved engine.last_frame instead of
            // trusting render-state clean bits.
            const auto dirty_full = GHOSTTY_RENDER_STATE_DIRTY_FULL;
            ghostty_render_state_set(engine.render, GHOSTTY_RENDER_STATE_OPTION_DIRTY, &dirty_full);
        }
    }
    return result;
}

// Network frames arrive with explicit boundaries. Feed a complete frame under
// the owning Kotlin lock, leaving the descriptor for outgoing terminal input.
extern "C" JNIEXPORT void JNICALL Java_dev_local_ghostterm_runtime_HistoryNative_feed(
    JNIEnv* env, jobject, jlong handle, jbyteArray payload
) {
    auto& engine = *reinterpret_cast<Engine*>(handle);
    const auto size = env->GetArrayLength(payload);
    if (size == 0) return;
    auto bytes = env->GetByteArrayElements(payload, nullptr);
    if (!bytes) return;
    sync_theme(engine);
    write_vt(engine, reinterpret_cast<const uint8_t*>(bytes), size);
    env->ReleaseByteArrayElements(payload, bytes, JNI_ABORT);
}
