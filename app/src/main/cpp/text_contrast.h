#pragma once

// Keeps text readable on the light theme. Programs pick colours for a dark screen, so a pale yellow
// lands on cream. Only the lightness of the text moves: yellow turns gold, never blue. A pair that
// already reads well is returned untouched, so programs that know about light themes keep their look.

#include <ghostty/vt.h>
#include <algorithm>
#include <array>
#include <cmath>
#include <cstddef>
#include <cstdint>

namespace text_contrast {

// WCAG contrast ratios. Black or white always reaches at least 4.58 on any background.
enum class Goal : uint8_t { Text, Dim, Line };

constexpr float ratio(Goal goal) {
    return goal == Goal::Text ? 4.5f : goal == Goal::Dim ? 3.5f : 3.0f;
}

// Shapes that join the background next to them. Recolouring one would leave a visible seam.
constexpr bool fills(uint32_t point) {
    return (point >= 0x2580 && point <= 0x259f) ||  // block elements
        (point >= 0xe0b0 && point <= 0xe0d7) ||     // Powerline separators
        (point >= 0x1fb00 && point <= 0x1fbff);     // legacy computing
}

constexpr bool draws_line(uint32_t point) { return point >= 0x2500 && point <= 0x257f; }

struct Linear { float r, g, b; };
struct Oklab { float l, a, b; };

inline float linear(uint8_t channel) {
    static const std::array<float, 256> table = [] {
        std::array<float, 256> out{};
        for (int i = 0; i < 256; ++i) {
            const float c = static_cast<float>(i) / 255.0f;
            out[i] = c <= 0.04045f ? c / 12.92f : std::pow((c + 0.055f) / 1.055f, 2.4f);
        }
        return out;
    }();
    return table[channel];
}

inline float luminance(GhosttyColorRgb c) {
    return 0.2126f * linear(c.r) + 0.7152f * linear(c.g) + 0.0722f * linear(c.b);
}

inline float contrast(float a, float b) { return (std::max(a, b) + 0.05f) / (std::min(a, b) + 0.05f); }

inline Oklab to_oklab(GhosttyColorRgb c) {
    const float r = linear(c.r), g = linear(c.g), b = linear(c.b);
    const float l = std::cbrt(0.4122214708f * r + 0.5363325363f * g + 0.0514459929f * b);
    const float m = std::cbrt(0.2119034982f * r + 0.6806995451f * g + 0.1073969566f * b);
    const float s = std::cbrt(0.0883024619f * r + 0.2817188376f * g + 0.6299787005f * b);
    return {0.2104542553f * l + 0.7936177850f * m - 0.0040720468f * s,
        1.9779984951f * l - 2.4285922050f * m + 0.4505937099f * s,
        0.0259040371f * l + 0.7827717662f * m - 0.8086757660f * s};
}

inline Linear to_linear(Oklab c) {
    const float l = c.l + 0.3963377774f * c.a + 0.2158037573f * c.b;
    const float m = c.l - 0.1055613458f * c.a - 0.0638541728f * c.b;
    const float s = c.l - 0.0894841775f * c.a - 1.2914855480f * c.b;
    const float l3 = l * l * l, m3 = m * m * m, s3 = s * s * s;
    return {4.0767416621f * l3 - 3.3077115913f * m3 + 0.2309699292f * s3,
        -1.2684380046f * l3 + 2.6097574011f * m3 - 0.3413193965f * s3,
        -0.0041960863f * l3 - 0.7034186147f * m3 + 1.7076147010f * s3};
}

inline uint8_t to_channel(float value) {
    const float c = std::clamp(value, 0.0f, 1.0f);
    const float encoded = c <= 0.0031308f ? 12.92f * c : 1.055f * std::pow(c, 1.0f / 2.4f) - 0.055f;
    return static_cast<uint8_t>(std::lround(encoded * 255.0f));
}

/** The same hue at another lightness, with only as much colour as the screen can show there. */
inline GhosttyColorRgb at_lightness(Oklab c, float lightness) {
    const auto mixed = [&](float chroma) { return to_linear({lightness, c.a * chroma, c.b * chroma}); };
    const auto shown = [](Linear v) {
        const auto inside = [](float x) { return x >= -0.0005f && x <= 1.0005f; };
        return inside(v.r) && inside(v.g) && inside(v.b);
    };
    float keep = 1.0f;
    if (!shown(mixed(keep))) {
        float low = 0.0f, high = 1.0f;
        for (int i = 0; i < 8; ++i) {
            const float middle = (low + high) / 2;
            (shown(mixed(middle)) ? low : high) = middle;
        }
        keep = low;
    }
    const Linear out = mixed(keep);
    return {to_channel(out.r), to_channel(out.g), to_channel(out.b)};
}

/** The text colour nearest to `text` that reaches the goal on `paper`. */
inline GhosttyColorRgb solve(GhosttyColorRgb text, GhosttyColorRgb paper, Goal goal) {
    const float want = ratio(goal), under = luminance(paper), over = luminance(text);
    if (contrast(over, under) >= want) return text;
    // Stay on the side the program chose, unless even pure black or white falls short there.
    const float white = contrast(1.0f, under), black = contrast(0.0f, under);
    bool lighten = white > black;
    if (over > under && white >= want) lighten = true;
    if (over < under && black >= want) lighten = false;
    const Oklab from = to_oklab(text);
    const float end = lighten ? 1.0f : 0.0f;
    GhosttyColorRgb best = lighten ? GhosttyColorRgb{255, 255, 255} : GhosttyColorRgb{0, 0, 0};
    float low = 0.0f, high = 1.0f;
    for (int i = 0; i < 10; ++i) {
        const float middle = (low + high) / 2;
        const auto candidate = at_lightness(from, from.l + (end - from.l) * middle);
        if (contrast(luminance(candidate), under) >= want) {
            best = candidate;
            high = middle;
        } else {
            low = middle;
        }
    }
    return best;
}

/** What dim text looks like once drawn: the renderer paints it at alpha 96 of 255. */
inline GhosttyColorRgb dimmed(GhosttyColorRgb text, GhosttyColorRgb paper) {
    const auto mix = [](uint8_t a, uint8_t b) { return static_cast<uint8_t>((a * 96 + b * 159 + 127) / 255); };
    return {mix(text.r, paper.r), mix(text.g, paper.g), mix(text.b, paper.b)};
}

/** Remembers solved pairs in a 512-set x 4-way cache (~23 KB) with per-set round-robin eviction. */
class Cache {
public:
    GhosttyColorRgb readable(GhosttyColorRgb text, GhosttyColorRgb paper, Goal goal) {
        const uint64_t key = 1ull << 63 | static_cast<uint64_t>(goal) << 48 | packed(text) << 24 | packed(paper);
        const std::size_t set = static_cast<std::size_t>((key * 0x9e3779b97f4a7c15ull) >> 55);
        const std::size_t base = set * kWays;
        std::size_t empty = kWays;
        for (std::size_t way = 0; way < kWays; ++way) {
            const uint64_t existing = keys[base + way];
            if (existing == key) return colours[base + way];
            if (existing == 0) {
                empty = way;
                break;
            }
        }
        const GhosttyColorRgb solved = solve(text, paper, goal);
        std::size_t victim = empty;
        if (victim == kWays) {
            victim = next_way[set];
            next_way[set] = static_cast<uint8_t>((victim + 1) & (kWays - 1));
        }
        keys[base + victim] = key;
        colours[base + victim] = solved;
        return solved;
    }

private:
    static constexpr std::size_t kSets = 512;
    static constexpr std::size_t kWays = 4;
    static uint64_t packed(GhosttyColorRgb c) {
        return static_cast<uint64_t>(c.r) << 16 | static_cast<uint64_t>(c.g) << 8 | c.b;
    }
    std::array<uint64_t, kSets * kWays> keys{};
    std::array<GhosttyColorRgb, kSets * kWays> colours{};
    std::array<uint8_t, kSets> next_way{};
};

}  // namespace text_contrast
