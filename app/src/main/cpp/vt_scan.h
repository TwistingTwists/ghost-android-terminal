// A byte-level observer for the VT stream.
//
// consume() hands every byte of the pty to ghostty_terminal_vt_write() and to this scanner, in
// the same call, from the same buffer. The scanner only reads: what the grid sees is decided by
// the terminal, not by what is reported here. It exists so the JVM can learn the four moments
// that matter around a reconnect boundary and nowhere else in the JNI surface:
//
//   kClear      ED2 / ED3 — the screen is about to be painted from scratch
//   kReset      RIS       — a hard reset
//   kSoftReset  DECSTR    — the modes and the scroll region went back to their defaults
//   kPrompt     OSC 133   — a shell prompt mark: the program is about to wait for input
//
// It also tracks where in the escape grammar the parser is, which is what a resync needs to
// know before it cancels a half-read sequence. State is per byte and carries across vt_write()
// boundaries, because a pty read can split a sequence anywhere (measured in
// tools/diag/README.md section 4a: the parser state survives a split, so a scanner that reset
// per chunk would report the wrong state).
//
// The grammar is the one every VT parser implements (ECMA-48 / xterm's ctlseqs): CSI, OSC, DCS,
// SOS/PM/APC strings, and the two-byte introducer ESC followed by optional intermediates. CAN
// (0x18) and SUB (0x1a) both abort any of them; resync feeds the terminal CAN, because this
// terminal draws SUB as a control picture once the sequence has been cancelled.
#ifndef GHOSTTERM_VT_SCAN_H
#define GHOSTTERM_VT_SCAN_H

#include <cstddef>
#include <cstdint>
#include <cstring>
#if defined(__aarch64__) && defined(__ARM_NEON)
#include <arm_neon.h>
#endif

namespace vt_scan {

/** The milestones reported to Kotlin, one bit each. */
enum Event : uint8_t {
    kClear = 1u << 0,
    kReset = 1u << 1,
    kSoftReset = 1u << 2,
    kPrompt = 1u << 3,
};

/** Where the parser is, as far as a reconnect boundary is concerned. */
enum class State : uint8_t {
    Ground = 0,
    Escape = 1,
    Csi = 2,
    Osc = 3,
    String = 4,  // DCS, SOS, PM, APC
};

class Scanner {
  public:
    void scan(const uint8_t* data, size_t length) {
        size_t index = 0;
        while (index < length) {
            if (grammar == Grammar::Ground) {
                index = skipGround(data, index, length);
                if (index >= length) break;
            }
            step(data[index++]);
        }
    }

    /** The milestones seen since the last call; forgets them. */
    uint8_t take() {
        const uint8_t seen = events;
        events = 0;
        return seen;
    }

    uint8_t peek() const { return events; }

    State at() const { return where; }

    bool pending() const { return where != State::Ground; }

  private:
    // CSI parameters and OSC commands are only inspected, never interpreted, so a handful of
    // bytes is enough: ED/ED3 (one parameter) and DECSTR ('!') are all this needs to recognise.
    static constexpr size_t kBuffer = 8;

    enum class Grammar : uint8_t { Ground, Escape, EscapeIntermediate, Csi, CsiIntermediate, Osc, OscEscape, Dcs, DcsEscape };

    Grammar grammar = Grammar::Ground;
    State where = State::Ground;
    uint8_t events = 0;
    char parameters[kBuffer] = {};
    size_t parameterLength = 0;
    char command[kBuffer] = {};
    size_t commandLength = 0;

    void enter(Grammar next, State reported) {
        grammar = next;
        where = reported;
    }

    void enterCsi() {
        enter(Grammar::Csi, State::Csi);
        parameterLength = 0;
    }

    void enterOsc() {
        enter(Grammar::Osc, State::Osc);
        commandLength = 0;
    }

    void enterString() { enter(Grammar::Dcs, State::String); }

    void ground() { enter(Grammar::Ground, State::Ground); }

    void remember(char byte) {
        if (parameterLength < kBuffer) parameters[parameterLength++] = byte;
    }

    /** The OSC is over: OSC 133 is a prompt mark, everything else is not reported. */
    void finishOsc() {
        const bool digits = commandLength >= 3 && command[0] == '1' && command[1] == '3' && command[2] == '3';
        if (digits && (commandLength == 3 || command[3] == ';')) events |= kPrompt;
    }

    /** A final byte arrived: ED2/ED3 and DECSTR are the two moments the boundary cares about. */
    void finishCsi(char last) {
        if (last == 'J') {
            const bool second = parameterLength == 1 && (parameters[0] == '2' || parameters[0] == '3');
            const bool padded = parameterLength == 2 && parameters[0] == '0' && (parameters[1] == '2' || parameters[1] == '3');
            if (second || padded) events |= kClear;
        } else if (last == 'p' && parameterLength == 1 && parameters[0] == '!') {
            events |= kSoftReset;
        }
    }

    /**
     * Fast-skip bytes in Grammar::Ground that cannot change parser state.
     * Only ESC (0x1b) and C1 introducers (0x90, 0x98, 0x9b, 0x9d, 0x9e, 0x9f) can leave Ground.
     */
    static bool isGroundTrigger(uint8_t b) {
        return b == 0x1b || b == 0x90 || b == 0x98 || b == 0x9b || b == 0x9d || b == 0x9e || b == 0x9f;
    }

    static size_t skipGround(const uint8_t* data, size_t index, size_t length) {
#if defined(__aarch64__) && defined(__ARM_NEON)
        static constexpr uint8_t kC1Table[16] = {
            1, 0, 0, 0, 0, 0, 0, 0,  // 0x90
            1, 0, 0, 1, 0, 1, 1, 1,  // 0x98, 0x9b, 0x9d, 0x9e, 0x9f
        };
        const uint8x16_t esc = vdupq_n_u8(0x1b);
        const uint8x16_t c1Base = vdupq_n_u8(0x90);
        const uint8x16_t c1Lut = vld1q_u8(kC1Table);
        while (index + 64 <= length) {
            const uint8x16_t v0 = vld1q_u8(data + index);
            const uint8x16_t v1 = vld1q_u8(data + index + 16);
            const uint8x16_t v2 = vld1q_u8(data + index + 32);
            const uint8x16_t v3 = vld1q_u8(data + index + 48);
            const uint8x16_t h0 = vorrq_u8(vceqq_u8(v0, esc), vqtbl1q_u8(c1Lut, vsubq_u8(v0, c1Base)));
            const uint8x16_t h1 = vorrq_u8(vceqq_u8(v1, esc), vqtbl1q_u8(c1Lut, vsubq_u8(v1, c1Base)));
            const uint8x16_t h2 = vorrq_u8(vceqq_u8(v2, esc), vqtbl1q_u8(c1Lut, vsubq_u8(v2, c1Base)));
            const uint8x16_t h3 = vorrq_u8(vceqq_u8(v3, esc), vqtbl1q_u8(c1Lut, vsubq_u8(v3, c1Base)));
            if (vmaxvq_u8(vorrq_u8(vorrq_u8(h0, h1), vorrq_u8(h2, h3))) != 0) break;
            index += 64;
        }
        while (index + 16 <= length) {
            const uint8x16_t v = vld1q_u8(data + index);
            const uint8x16_t h = vorrq_u8(vceqq_u8(v, esc), vqtbl1q_u8(c1Lut, vsubq_u8(v, c1Base)));
            if (vmaxvq_u8(h) != 0) break;
            index += 16;
        }
#else
        constexpr uint64_t kOnes = 0x0101010101010101ULL;
        constexpr uint64_t kHigh = 0x8080808080808080ULL;
        constexpr uint64_t kEsc = 0x1b1b1b1b1b1b1b1bULL;
        constexpr uint64_t kMask = 0xf0f0f0f0f0f0f0f0ULL;
        constexpr uint64_t kC1 = 0x9090909090909090ULL;
        while (index + 8 <= length) {
            uint64_t word = 0;
            std::memcpy(&word, data + index, sizeof(word));
            const uint64_t xEsc = word ^ kEsc;
            const uint64_t xC1 = (word & kMask) ^ kC1;
            const uint64_t hit = (((xEsc - kOnes) & ~xEsc) | ((xC1 - kOnes) & ~xC1)) & kHigh;
            if (hit != 0) break;
            index += 8;
        }
#endif
        while (index < length) {
            if (isGroundTrigger(data[index])) break;
            ++index;
        }
        return index;
    }

    void step(uint8_t byte) {
        switch (grammar) {
            case Grammar::Ground:
                switch (byte) {
                    case 0x1b: enter(Grammar::Escape, State::Escape); break;
                    case 0x9b: enterCsi(); break;                      // 8-bit CSI
                    case 0x9d: enterOsc(); break;                      // 8-bit OSC
                    case 0x90: case 0x98: case 0x9e: case 0x9f: enterString(); break;
                    default: break;
                }
                break;
            case Grammar::Escape:
                if (byte == 0x1b) break;                               // ESC restarts the sequence
                if (byte <= 0x17 || byte == 0x19 || (byte >= 0x1c && byte <= 0x1f)) break;  // C0 executed
                if (byte == 0x18 || byte == 0x1a) { ground(); break; }  // CAN, SUB cancel
                if (byte == '[') { enterCsi(); }
                else if (byte == ']') { enterOsc(); }
                else if (byte == 'P' || byte == 'X' || byte == '^' || byte == '_') enterString();
                else if (byte >= 0x20 && byte <= 0x2f) {
                    remember(static_cast<char>(byte));
                    enter(Grammar::EscapeIntermediate, State::Escape);
                } else {
                    if (byte == 'c') events |= kReset;  // RIS
                    ground();
                }
                break;
            case Grammar::EscapeIntermediate:
                if (byte == 0x1b) { enter(Grammar::Escape, State::Escape); }
                else if (byte == 0x18 || byte == 0x1a) { ground(); }
                else if (byte >= 0x20 && byte <= 0x2f) { remember(static_cast<char>(byte)); }
                else if (byte >= 0x30 && byte <= 0x7e) ground();
                break;
            case Grammar::Csi:
                if (byte == 0x1b) { enter(Grammar::Escape, State::Escape); }
                else if (byte == 0x18 || byte == 0x1a) ground();
                else if (byte >= 0x20 && byte <= 0x2f) {
                    remember(static_cast<char>(byte));
                    enter(Grammar::CsiIntermediate, State::Csi);
                } else if (byte >= 0x40 && byte <= 0x7e) {
                    finishCsi(static_cast<char>(byte));
                    ground();
                } else if (byte >= 0x30 && byte <= 0x3f) {
                    remember(static_cast<char>(byte));
                }
                break;
            case Grammar::CsiIntermediate:
                if (byte == 0x1b) { enter(Grammar::Escape, State::Escape); }
                else if (byte == 0x18 || byte == 0x1a) ground();
                else if (byte >= 0x20 && byte <= 0x2f) remember(static_cast<char>(byte));
                else if (byte >= 0x40 && byte <= 0x7e) {
                    finishCsi(static_cast<char>(byte));
                    ground();
                }
                break;
            case Grammar::Osc:
                if (byte == 0x1b) enter(Grammar::OscEscape, State::Osc);
                else if (byte == 0x07 || byte == 0x9c) { finishOsc(); ground(); }   // BEL, ST
                else if (byte == 0x18 || byte == 0x1a) ground();
                else if (commandLength < kBuffer) command[commandLength++] = static_cast<char>(byte);
                break;
            case Grammar::OscEscape:
                if (byte == '\\') { finishOsc(); ground(); }
                else if (byte != 0x1b) enter(Grammar::Osc, State::Osc);
                break;
            case Grammar::Dcs:
                if (byte == 0x1b) enter(Grammar::DcsEscape, State::String);
                else if (byte == 0x9c || byte == 0x18 || byte == 0x1a) ground();
                break;
            case Grammar::DcsEscape:
                if (byte == '\\') ground();
                else if (byte != 0x1b) enter(Grammar::Dcs, State::String);
                break;
        }
    }
};

}  // namespace vt_scan

#endif  // GHOSTTERM_VT_SCAN_H
