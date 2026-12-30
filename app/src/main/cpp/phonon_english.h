#ifndef GHOSTTERM_PHONON_ENGLISH_H
#define GHOSTTERM_PHONON_ENGLISH_H

#include <cstddef>
#include <cstdint>
#include <cstdlib>
#include <string>
#include <vector>

extern "C" {
#include "phonon25.h"
}

namespace ghostterm {

/** 64-byte aligned owning buffer for contiguous int8 joint weight matrices. */
struct AlignedInt8Buffer {
    int8_t *data = nullptr;
    size_t size = 0;

    AlignedInt8Buffer() = default;
    ~AlignedInt8Buffer() { std::free(data); }
    AlignedInt8Buffer(const AlignedInt8Buffer &) = delete;
    AlignedInt8Buffer &operator=(const AlignedInt8Buffer &) = delete;

    AlignedInt8Buffer(AlignedInt8Buffer &&other) noexcept : data(other.data), size(other.size) {
        other.data = nullptr;
        other.size = 0;
    }

    AlignedInt8Buffer &operator=(AlignedInt8Buffer &&other) noexcept {
        if (this != &other) {
            std::free(data);
            data = other.data;
            size = other.size;
            other.data = nullptr;
            other.size = 0;
        }
        return *this;
    }

    bool allocate(size_t count) {
        std::free(data);
        data = nullptr;
        size = 0;
        if (count == 0) return true;
        void *ptr = nullptr;
        if (posix_memalign(&ptr, 64, count) != 0 || !ptr) return false;
        data = static_cast<int8_t *>(ptr);
        size = count;
        return true;
    }
};

/** Compact per-row symmetric int8 joint head holding only allowed vocab rows plus duration rows. */
struct CompactJointHead {
    int dim = 0;          // Feature width K (P25_JOINT_DIM = 640 in Phonon 2.5).
    int vocab_count = 0;  // Number of compacted vocab rows (<= P25_VOCAB).
    int duration_count = 0;  // Number of duration rows appended after vocab rows (P25_N_DURATIONS).
    int total_rows = 0;   // vocab_count + duration_count.
    AlignedInt8Buffer weights;       // [total_rows * dim], row-major symmetric int8 weights.
    std::vector<int32_t> row_offsets;  // [total_rows], 128 * sum_k(weights[r, k]) for uint8 ReLU shift.
    std::vector<float> scales;       // [total_rows], per-row dequant scale (max_abs / 127.0f).
    std::vector<float> biases;       // [total_rows], head_b[orig_row].
    std::vector<int32_t> token_ids;  // [vocab_count], compact row -> original vocab token ID.
};

struct CompactJointResult {
    int token_id;        // Original vocab token ID in [0, P25_VOCAB).
    int duration_index;  // Winning duration index in [0, duration_count).
};

/** True when a SentencePiece piece is safe for English-only decoding (ASCII plus apostrophe). */
bool isEnglishPhononPiece(const char *piece);

/** Populates an 8193-entry mask allowing blank/special ids and ASCII/English SentencePiece pieces. */
void buildEnglishPhononMask(const P25Tokens *tokens, uint8_t mask[P25_VOCAB]);

/**
 * Compacts allowed vocab rows (allowed_mask == nullptr keeps all vocab_size rows) plus n_durations
 * rows from FP32 row-major head_w[vocab_size + n_durations, dim] and head_b into per-row symmetric
 * int8. Returns true on success.
 */
bool buildCompactJointHead(
    const float *head_w,
    const float *head_b,
    int vocab_size,
    int n_durations,
    int dim,
    const uint8_t *allowed_mask,
    CompactJointHead *out
);

/** Convenience wrapper building a CompactJointHead from a loaded P25Model. */
bool buildCompactJointHead(
    const P25Model *model,
    const uint8_t *allowed_mask,
    CompactJointHead *out
);

/**
 * Runs one joint step (ReLU(enc_t + dec_out) -> shifted unsigned 8-bit quantization -> int8 dot
 * products + bias) and returns the argmax original vocab token ID and duration index.
 */
CompactJointResult compactJointArgmax(
    const CompactJointHead &head,
    const float *enc_t,
    const float *dec_out
);

/** Greedy TDT decode skipping any token whose mask entry is 0. */
std::vector<P25Token> greedyDecodeMasked(
    const P25Model *model,
    const float *enc_out,
    int frames,
    const uint8_t *allowed_mask
);

/** Greedy TDT decode using a pre-compacted int8 joint head. */
std::vector<P25Token> greedyDecodeCompact(
    const P25Model *model,
    const float *enc_out,
    int frames,
    const CompactJointHead &compact_joint
);

/** Transcribes mono PCM float32 samples with an optional token allow-mask and optional compact joint. */
int transcribeMasked(
    const P25Engine *engine,
    const float *audio,
    int n_samples,
    int sample_rate,
    const uint8_t *allowed_mask,
    std::string *out_text,
    const CompactJointHead *compact_joint = nullptr
);

}  // namespace ghostterm

#endif  // GHOSTTERM_PHONON_ENGLISH_H
