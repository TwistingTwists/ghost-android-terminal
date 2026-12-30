#pragma once

#include <cstddef>
#include <cstdint>
#include <cstring>
#include <limits>
#include <vector>

namespace frame_delta {

struct RowHash {
    uint64_t lo = 0;
    uint64_t hi = 0;

    bool operator==(const RowHash& other) const noexcept {
        return lo == other.lo && hi == other.hi;
    }
    bool operator!=(const RowHash& other) const noexcept {
        return !(*this == other);
    }
};

// Incremental 128-bit MurmurHash3_x64_128 over resolved rendered cell state.
// Every cell feeds an injective, self-delimiting stream of (fg, bg, style, span, text, uri),
// making cross-page style/link ID renumbering invisible and accidental collisions negligible (2^-128).
class RowHasher {
public:
    void feed_u64(uint64_t value) noexcept {
        if (!has_first_) {
            k1_ = value;
            has_first_ = true;
        } else {
            mix_block(k1_, value);
            has_first_ = false;
        }
        ++words_;
    }

    void feed_u16s(const uint16_t* data, size_t count) noexcept {
        size_t i = 0;
        while (i + 4 <= count) {
            const uint64_t packed =
                static_cast<uint64_t>(data[i]) |
                (static_cast<uint64_t>(data[i + 1]) << 16) |
                (static_cast<uint64_t>(data[i + 2]) << 32) |
                (static_cast<uint64_t>(data[i + 3]) << 48);
            feed_u64(packed);
            i += 4;
        }
        if (i < count) {
            uint64_t tail = 0;
            for (size_t b = 0; i + b < count; ++b) {
                tail |= static_cast<uint64_t>(data[i + b]) << (b * 16);
            }
            feed_u64(tail);
        }
    }

    void feed_bytes(const uint8_t* data, size_t count) noexcept {
        size_t i = 0;
        while (i + 8 <= count) {
            uint64_t packed = 0;
            std::memcpy(&packed, data + i, 8);
            feed_u64(packed);
            i += 8;
        }
        if (i < count) {
            uint64_t tail = 0;
            std::memcpy(&tail, data + i, count - i);
            feed_u64(tail);
        }
    }

    void feed_cell(
        uint8_t fg_r, uint8_t fg_g, uint8_t fg_b,
        uint8_t bg_r, uint8_t bg_g, uint8_t bg_b,
        uint16_t style_bits, uint16_t span,
        const uint16_t* text, size_t text_len,
        const uint8_t* uri, size_t uri_len
    ) noexcept {
        const uint64_t color_word =
            (static_cast<uint64_t>(style_bits) << 48) |
            (static_cast<uint64_t>(fg_r) << 40) |
            (static_cast<uint64_t>(fg_g) << 32) |
            (static_cast<uint64_t>(fg_b) << 24) |
            (static_cast<uint64_t>(bg_r) << 16) |
            (static_cast<uint64_t>(bg_g) << 8) |
            static_cast<uint64_t>(bg_b);
        const uint16_t text_tag = text_len >= 0xffffu ? 0xffffu : static_cast<uint16_t>(text_len);
        const uint16_t uri_tag = uri_len >= 0xffffu ? 0xffffu : static_cast<uint16_t>(uri_len);
        const uint16_t inline_ch = text_len == 1 ? text[0] : 0;
        const uint64_t meta_word =
            (static_cast<uint64_t>(span) << 48) |
            (static_cast<uint64_t>(uri_tag) << 32) |
            (static_cast<uint64_t>(text_tag) << 16) |
            static_cast<uint64_t>(inline_ch);
        feed_u64(color_word);
        feed_u64(meta_word);
        if (text_tag == 0xffffu || uri_tag == 0xffffu) {
            feed_u64(static_cast<uint64_t>(text_len));
            feed_u64(static_cast<uint64_t>(uri_len));
        }
        if (text_len > 1) feed_u16s(text, text_len);
        if (uri_len > 0) feed_bytes(uri, uri_len);
    }

    RowHash finish() const noexcept {
        uint64_t h1 = h1_;
        uint64_t h2 = h2_;
        if (has_first_) {
            uint64_t k1 = k1_;
            k1 *= kC1;
            k1 = rotl64(k1, 31);
            k1 *= kC2;
            h1 ^= k1;
        }
        const uint64_t len = words_ * 8;
        h1 ^= len;
        h2 ^= len;
        h1 += h2;
        h2 += h1;
        h1 = fmix64(h1);
        h2 = fmix64(h2);
        h1 += h2;
        h2 += h1;
        return {h1, h2};
    }

private:
    static constexpr uint64_t kC1 = 0x87c37b91114253d5ULL;
    static constexpr uint64_t kC2 = 0x4cf5ad432745937fULL;

    static constexpr uint64_t rotl64(uint64_t x, int r) noexcept {
        return (x << r) | (x >> (64 - r));
    }

    static constexpr uint64_t fmix64(uint64_t k) noexcept {
        k ^= k >> 33;
        k *= 0xff51afd7ed558ccdULL;
        k ^= k >> 33;
        k *= 0xc4ceb9fe1a85ec53ULL;
        k ^= k >> 33;
        return k;
    }

    void mix_block(uint64_t k1, uint64_t k2) noexcept {
        k1 *= kC1;
        k1 = rotl64(k1, 31);
        k1 *= kC2;
        h1_ ^= k1;
        h1_ = rotl64(h1_, 27);
        h1_ += h2_;
        h1_ = h1_ * 5 + 0x52dce729ULL;

        k2 *= kC2;
        k2 = rotl64(k2, 33);
        k2 *= kC1;
        h2_ ^= k2;
        h2_ = rotl64(h2_, 31);
        h2_ += h1_;
        h2_ = h2_ * 5 + 0x38495ab5ULL;
    }

    uint64_t h1_ = 0x9e3779b97f4a7c15ULL;
    uint64_t h2_ = 0xbf58476d1ce4e5b9ULL;
    uint64_t k1_ = 0;
    uint64_t words_ = 0;
    bool has_first_ = false;
};

struct RowMatch {
    enum class Kind : uint8_t {
        None,
        // Matches prev[row + displacement]: 0 extra bytes, hits RowRecordings by identity.
        Displaced,
        // Matches prev[source_row]: 2 extra bytes (source_row), handles fixed headers/DECSTBM/alt-screen.
        Indexed,
    };
    Kind kind = Kind::None;
    uint16_t source_row = 0;
};

inline int compute_live_displacement(uint64_t prev_position, uint64_t current_position, uint16_t rows) noexcept {
    if (rows == 0 || prev_position == current_position) return 0;
    constexpr uint64_t kMaxWireDisplacement = static_cast<uint64_t>(std::numeric_limits<int16_t>::max());
    if (current_position > prev_position) {
        const uint64_t delta = current_position - prev_position;
        return (delta < rows && delta <= kMaxWireDisplacement) ? static_cast<int>(delta) : 0;
    }
    const uint64_t delta = prev_position - current_position;
    return (delta < rows && delta <= kMaxWireDisplacement) ? -static_cast<int>(delta) : 0;
}

inline RowMatch find_matching_row(
    const std::vector<RowHash>& prev_hashes,
    uint32_t row,
    int displacement,
    const RowHash& target
) noexcept {
    const size_t count = prev_hashes.size();
    const int expected = static_cast<int>(row) + displacement;
    if (expected >= 0 && static_cast<size_t>(expected) < count &&
        prev_hashes[static_cast<size_t>(expected)] == target) {
        return {RowMatch::Kind::Displaced, static_cast<uint16_t>(expected)};
    }
    if (displacement != 0 && row < count && prev_hashes[row] == target) {
        return {RowMatch::Kind::Indexed, static_cast<uint16_t>(row)};
    }
    if (count <= 512) {
        for (size_t i = 0; i < count; ++i) {
            if (prev_hashes[i] == target) {
                return {RowMatch::Kind::Indexed, static_cast<uint16_t>(i)};
            }
        }
    }
    return {};
}

}  // namespace frame_delta
