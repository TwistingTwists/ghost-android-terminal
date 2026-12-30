#include "phonon_english.h"

#include <cmath>
#include <cstdlib>
#include <cstring>
#include <memory>
#include <new>

extern "C" {
#include "threadpool.h"
}

#if defined(__aarch64__) || defined(__ARM_NEON)
#include <arm_neon.h>
#endif

namespace ghostterm {
namespace {

constexpr int kDurations[P25_N_DURATIONS] = {0, 1, 2, 3, 4};
constexpr double kDropoutSeconds = 2.0;
constexpr float kDropoutSpeechMin = 0.40f;
constexpr float kDropoutToneMax = 0.90f;
constexpr double kSplitMinSeconds = 6.0;
constexpr int kSplitMaxDepth = 2;

struct FreeDeleter {
    void operator()(void *ptr) const noexcept { std::free(ptr); }
};

template <typename T>
using UniqueC = std::unique_ptr<T, FreeDeleter>;

int argmaxUnmasked(const float *values, int count) {
    if (count <= 0) return 0;
    int best = 0;
    for (int i = 1; i < count; ++i) {
        if (values[i] > values[best]) best = i;
    }
    return best;
}

int argmaxMasked(const float *values, int count, const uint8_t *allowed_mask) {
    if (!allowed_mask) return argmaxUnmasked(values, count);
    int best = -1;
    for (int i = 0; i < count; ++i) {
        if (!allowed_mask[i]) continue;
        if (best < 0 || values[i] > values[best]) best = i;
    }
    return best >= 0 ? best : P25_BLANK;
}

void quantizeRowSymmetric(
    const float *src,
    int dim,
    int8_t *dst,
    float *scale_out,
    int32_t *offset_out
) {
    float max_abs = 0.0f;
    for (int k = 0; k < dim; ++k) {
        if (!p25_is_finite(src[k])) continue;
        const float a = std::fabs(src[k]);
        if (a > max_abs) max_abs = a;
    }
    const float scale = max_abs / 127.0f;
    const float inv_scale = (p25_is_finite(max_abs) && max_abs > 0.0f) ? (127.0f / max_abs) : 0.0f;
    if (p25_is_finite(max_abs) && max_abs > 0.0f &&
        p25_is_finite(scale) && scale > 0.0f &&
        p25_is_finite(inv_scale)) {
        *scale_out = scale;
        int32_t row_sum = 0;
        for (int k = 0; k < dim; ++k) {
            int q = 0;
            if (p25_is_finite(src[k])) {
                const float scaled = src[k] * inv_scale;
                if (p25_is_finite(scaled)) {
                    q = static_cast<int>(std::lrintf(scaled));
                    if (q > 127) q = 127;
                    if (q < -127) q = -127;
                }
            }
            dst[k] = static_cast<int8_t>(q);
            row_sum += q;
        }
        *offset_out = row_sum * 128;
    } else {
        *scale_out = 0.0f;
        *offset_out = 0;
        std::memset(dst, 0, static_cast<size_t>(dim));
    }
}

inline uint32_t opaqueFloatBits(float x) {
    uint32_t bits = 0;
    std::memcpy(&bits, &x, sizeof(bits));
#if defined(__GNUC__) || defined(__clang__)
    __asm__("" : "+r"(bits));
#else
    volatile uint32_t opaque = bits;
    bits = opaque;
#endif
    return bits;
}

float computeReluAndQuantize(
    const float *enc_t,
    const float *dec_out,
    int dim,
    float *hidden,
    int8_t *q_hidden
) {
    float max_abs = 0.0f;
    int k = 0;
#if defined(__aarch64__)
    const float32x4_t vzero = vdupq_n_f32(0.0f);
    float32x4_t vmax0 = vzero;
    float32x4_t vmax1 = vzero;
    for (; k + 8 <= dim; k += 8) {
        // vmaxnmq_f32 follows IEEE maxNum: NaN vs 0.0f yields 0.0f (matching scalar ReLU),
        // while +Inf propagates to max_abs where p25_is_finite() catches it below.
        const float32x4_t h0 = vmaxnmq_f32(vaddq_f32(vld1q_f32(enc_t + k), vld1q_f32(dec_out + k)), vzero);
        const float32x4_t h1 = vmaxnmq_f32(vaddq_f32(vld1q_f32(enc_t + k + 4), vld1q_f32(dec_out + k + 4)), vzero);
        vst1q_f32(hidden + k, h0);
        vst1q_f32(hidden + k + 4, h1);
        vmax0 = vmaxnmq_f32(vmax0, h0);
        vmax1 = vmaxnmq_f32(vmax1, h1);
    }
    max_abs = vmaxnmvq_f32(vmaxnmq_f32(vmax0, vmax1));
#endif
    for (; k < dim; ++k) {
        const float v = enc_t[k] + dec_out[k];
        const uint32_t bits = opaqueFloatBits(v);
        float h = 0.0f;
        if ((bits & 0x7f800000u) != 0x7f800000u) {
            h = v > 0.0f ? v : 0.0f;
        } else if (bits == 0x7f800000u) {
            return 0.0f;  // +Inf
        }
        hidden[k] = h;
        if (h > max_abs) max_abs = h;
    }

    if (!p25_is_finite(max_abs) || !(max_abs > 0.0f)) {
        return 0.0f;
    }

    // Since ReLU(enc_t + dec_out) >= 0, quantize across full 8-bit [0, 255] and shift by -128
    // to signed int8 [-128, 127] so vdotq_s32 gets 2x the resolution of 7-bit [0, 127].
    // The precomputed row_offsets[r] = 128 * sum_k(w_q[r, k]) restores the exact unsigned dot product.
    const float scale = max_abs / 255.0f;
    const float inv_scale = 255.0f / max_abs;
    if (!p25_is_finite(scale) || !(scale > 0.0f) || !p25_is_finite(inv_scale)) {
        return 0.0f;
    }
    int qk = 0;
#if defined(__aarch64__)
    const float32x4_t vinv = vdupq_n_f32(inv_scale);
    const int32x4_t vshift = vdupq_n_s32(128);
    for (; qk + 16 <= dim; qk += 16) {
        const int32x4_t i0 = vsubq_s32(vcvtnq_s32_f32(vmulq_f32(vld1q_f32(hidden + qk), vinv)), vshift);
        const int32x4_t i1 = vsubq_s32(vcvtnq_s32_f32(vmulq_f32(vld1q_f32(hidden + qk + 4), vinv)), vshift);
        const int32x4_t i2 = vsubq_s32(vcvtnq_s32_f32(vmulq_f32(vld1q_f32(hidden + qk + 8), vinv)), vshift);
        const int32x4_t i3 = vsubq_s32(vcvtnq_s32_f32(vmulq_f32(vld1q_f32(hidden + qk + 12), vinv)), vshift);
        const int16x8_t s01 = vcombine_s16(vqmovn_s32(i0), vqmovn_s32(i1));
        const int16x8_t s23 = vcombine_s16(vqmovn_s32(i2), vqmovn_s32(i3));
        const int8x16_t q = vcombine_s8(vqmovn_s16(s01), vqmovn_s16(s23));
        vst1q_s8(q_hidden + qk, q);
    }
#endif
    for (; qk < dim; ++qk) {
        const float scaled = hidden[qk] * inv_scale;
        int q = p25_is_finite(scaled) ? static_cast<int>(std::lrintf(scaled)) - 128 : -128;
        if (q > 127) q = 127;
        if (q < -128) q = -128;
        q_hidden[qk] = static_cast<int8_t>(q);
    }
    return scale;
}

inline int32_t dotInt8Row(const int8_t *w, const int8_t *x, int dim) {
    int k = 0;
#if defined(__aarch64__) && defined(__ARM_FEATURE_DOTPROD)
    int32x4_t acc0 = vdupq_n_s32(0);
    int32x4_t acc1 = vdupq_n_s32(0);
    for (; k + 32 <= dim; k += 32) {
        acc0 = vdotq_s32(acc0, vld1q_s8(w + k), vld1q_s8(x + k));
        acc1 = vdotq_s32(acc1, vld1q_s8(w + k + 16), vld1q_s8(x + k + 16));
    }
    for (; k + 16 <= dim; k += 16) {
        acc0 = vdotq_s32(acc0, vld1q_s8(w + k), vld1q_s8(x + k));
    }
    int32_t sum = vaddvq_s32(vaddq_s32(acc0, acc1));
#elif defined(__aarch64__)
    int32x4_t acc = vdupq_n_s32(0);
    for (; k + 16 <= dim; k += 16) {
        const int8x16_t vw = vld1q_s8(w + k);
        const int8x16_t vx = vld1q_s8(x + k);
        acc = vpadalq_s16(acc, vmull_s8(vget_low_s8(vw), vget_low_s8(vx)));
        acc = vpadalq_s16(acc, vmull_high_s8(vw, vx));
    }
    int32_t sum = vaddvq_s32(acc);
#else
    int32_t sum = 0;
#endif
    for (; k < dim; ++k) {
        sum += static_cast<int32_t>(w[k]) * static_cast<int32_t>(x[k]);
    }
    return sum;
}

#if defined(__aarch64__) && defined(__ARM_FEATURE_DOTPROD)
inline int32x4_t dotInt8x4(
    const int8_t *w0,
    const int8_t *w1,
    const int8_t *w2,
    const int8_t *w3,
    const int8_t *x,
    int dim
) {
    int32x4_t acc0 = vdupq_n_s32(0);
    int32x4_t acc1 = vdupq_n_s32(0);
    int32x4_t acc2 = vdupq_n_s32(0);
    int32x4_t acc3 = vdupq_n_s32(0);
    int k = 0;
    for (; k + 64 <= dim; k += 64) {
        const int8x16_t vx0 = vld1q_s8(x + k);
        const int8x16_t vx1 = vld1q_s8(x + k + 16);
        const int8x16_t vx2 = vld1q_s8(x + k + 32);
        const int8x16_t vx3 = vld1q_s8(x + k + 48);

        acc0 = vdotq_s32(acc0, vld1q_s8(w0 + k), vx0);
        acc1 = vdotq_s32(acc1, vld1q_s8(w1 + k), vx0);
        acc2 = vdotq_s32(acc2, vld1q_s8(w2 + k), vx0);
        acc3 = vdotq_s32(acc3, vld1q_s8(w3 + k), vx0);

        acc0 = vdotq_s32(acc0, vld1q_s8(w0 + k + 16), vx1);
        acc1 = vdotq_s32(acc1, vld1q_s8(w1 + k + 16), vx1);
        acc2 = vdotq_s32(acc2, vld1q_s8(w2 + k + 16), vx1);
        acc3 = vdotq_s32(acc3, vld1q_s8(w3 + k + 16), vx1);

        acc0 = vdotq_s32(acc0, vld1q_s8(w0 + k + 32), vx2);
        acc1 = vdotq_s32(acc1, vld1q_s8(w1 + k + 32), vx2);
        acc2 = vdotq_s32(acc2, vld1q_s8(w2 + k + 32), vx2);
        acc3 = vdotq_s32(acc3, vld1q_s8(w3 + k + 32), vx2);

        acc0 = vdotq_s32(acc0, vld1q_s8(w0 + k + 48), vx3);
        acc1 = vdotq_s32(acc1, vld1q_s8(w1 + k + 48), vx3);
        acc2 = vdotq_s32(acc2, vld1q_s8(w2 + k + 48), vx3);
        acc3 = vdotq_s32(acc3, vld1q_s8(w3 + k + 48), vx3);
    }
    for (; k + 16 <= dim; k += 16) {
        const int8x16_t vx = vld1q_s8(x + k);
        acc0 = vdotq_s32(acc0, vld1q_s8(w0 + k), vx);
        acc1 = vdotq_s32(acc1, vld1q_s8(w1 + k), vx);
        acc2 = vdotq_s32(acc2, vld1q_s8(w2 + k), vx);
        acc3 = vdotq_s32(acc3, vld1q_s8(w3 + k), vx);
    }
    int32x4_t dots = vpaddq_s32(vpaddq_s32(acc0, acc1), vpaddq_s32(acc2, acc3));
    if (k < dim) {
        int32_t t0 = 0, t1 = 0, t2 = 0, t3 = 0;
        for (; k < dim; ++k) {
            const int32_t xk = static_cast<int32_t>(x[k]);
            t0 += static_cast<int32_t>(w0[k]) * xk;
            t1 += static_cast<int32_t>(w1[k]) * xk;
            t2 += static_cast<int32_t>(w2[k]) * xk;
            t3 += static_cast<int32_t>(w3[k]) * xk;
        }
        const int32_t tails[4] = {t0, t1, t2, t3};
        dots = vaddq_s32(dots, vld1q_s32(tails));
    }
    return dots;
}
#elif defined(__aarch64__)
inline int32x4_t dotInt8x4(
    const int8_t *w0,
    const int8_t *w1,
    const int8_t *w2,
    const int8_t *w3,
    const int8_t *x,
    int dim
) {
    int32x4_t acc0 = vdupq_n_s32(0);
    int32x4_t acc1 = vdupq_n_s32(0);
    int32x4_t acc2 = vdupq_n_s32(0);
    int32x4_t acc3 = vdupq_n_s32(0);
    int k = 0;
    for (; k + 16 <= dim; k += 16) {
        const int8x16_t vx = vld1q_s8(x + k);
        const int8x8_t vx_lo = vget_low_s8(vx);

        const int8x16_t vw0 = vld1q_s8(w0 + k);
        acc0 = vpadalq_s16(acc0, vmull_s8(vget_low_s8(vw0), vx_lo));
        acc0 = vpadalq_s16(acc0, vmull_high_s8(vw0, vx));

        const int8x16_t vw1 = vld1q_s8(w1 + k);
        acc1 = vpadalq_s16(acc1, vmull_s8(vget_low_s8(vw1), vx_lo));
        acc1 = vpadalq_s16(acc1, vmull_high_s8(vw1, vx));

        const int8x16_t vw2 = vld1q_s8(w2 + k);
        acc2 = vpadalq_s16(acc2, vmull_s8(vget_low_s8(vw2), vx_lo));
        acc2 = vpadalq_s16(acc2, vmull_high_s8(vw2, vx));

        const int8x16_t vw3 = vld1q_s8(w3 + k);
        acc3 = vpadalq_s16(acc3, vmull_s8(vget_low_s8(vw3), vx_lo));
        acc3 = vpadalq_s16(acc3, vmull_high_s8(vw3, vx));
    }
    int32x4_t dots = vpaddq_s32(vpaddq_s32(acc0, acc1), vpaddq_s32(acc2, acc3));
    if (k < dim) {
        int32_t t0 = 0, t1 = 0, t2 = 0, t3 = 0;
        for (; k < dim; ++k) {
            const int32_t xk = static_cast<int32_t>(x[k]);
            t0 += static_cast<int32_t>(w0[k]) * xk;
            t1 += static_cast<int32_t>(w1[k]) * xk;
            t2 += static_cast<int32_t>(w2[k]) * xk;
            t3 += static_cast<int32_t>(w3[k]) * xk;
        }
        const int32_t tails[4] = {t0, t1, t2, t3};
        dots = vaddq_s32(dots, vld1q_s32(tails));
    }
    return dots;
}
#endif

struct ArgmaxRangeResult {
    int best = -1;
    float best_val = 0.0f;
};

ArgmaxRangeResult argmaxCompactRangeSerial(
    const CompactJointHead &head,
    const int8_t *q_hidden,
    float x_scale,
    int start_row,
    int row_count
) {
    ArgmaxRangeResult out{};
    if (row_count <= 0) return out;
    const int dim = head.dim;
    const size_t stride = static_cast<size_t>(dim);
    const int8_t *weights = head.weights.data + static_cast<size_t>(start_row) * stride;
    const int32_t *row_offsets = head.row_offsets.data() + start_row;
    const float *scales = head.scales.data() + start_row;
    const float *biases = head.biases.data() + start_row;

    int best = 0;
    float best_val = 0.0f;
    bool has_best = false;
    int i = 0;

#if defined(__aarch64__)
    const float32x4_t vx_scale = vdupq_n_f32(x_scale);
    for (; i + 4 <= row_count; i += 4) {
        const int8_t *w0 = weights + static_cast<size_t>(i) * stride;
        const int32x4_t dots = vaddq_s32(
            dotInt8x4(
                w0,
                w0 + stride,
                w0 + stride * 2,
                w0 + stride * 3,
                q_hidden,
                dim
            ),
            vld1q_s32(row_offsets + i)
        );
        const float32x4_t fdots = vcvtq_f32_s32(dots);
        const float32x4_t combined_scales = vmulq_f32(vld1q_f32(scales + i), vx_scale);
        const float32x4_t logits = vfmaq_f32(vld1q_f32(biases + i), fdots, combined_scales);
        if (!has_best || vmaxvq_f32(logits) > best_val) {
            float vals[4];
            vst1q_f32(vals, logits);
            for (int j = 0; j < 4; ++j) {
                if (!has_best || vals[j] > best_val) {
                    best_val = vals[j];
                    best = i + j;
                    has_best = true;
                }
            }
        }
    }
#endif

    for (; i < row_count; ++i) {
        const int32_t dot = dotInt8Row(weights + static_cast<size_t>(i) * stride, q_hidden, dim) + row_offsets[i];
        const float val = static_cast<float>(dot) * (scales[i] * x_scale) + biases[i];
        if (!has_best || val > best_val) {
            best_val = val;
            best = i;
            has_best = true;
        }
    }
    out.best = best;
    out.best_val = best_val;
    return out;
}

constexpr int kCompactJointParallelMinRows = 1024;
constexpr int kMaxParallelWorkers = 64;

struct CompactArgmaxJob {
    const CompactJointHead *head;
    const int8_t *q_hidden;
    float x_scale;
    int start_row;
    int row_count;
    ArgmaxRangeResult *partials;
};

void compactArgmaxWorker(int tid, int nt, void *aux) {
    auto *job = static_cast<CompactArgmaxJob *>(aux);
    const int r0 = static_cast<int>((static_cast<int64_t>(job->row_count) * tid) / nt);
    const int r1 = static_cast<int>((static_cast<int64_t>(job->row_count) * (tid + 1)) / nt);
    ArgmaxRangeResult local = argmaxCompactRangeSerial(
        *job->head, job->q_hidden, job->x_scale, job->start_row + r0, r1 - r0
    );
    if (local.best >= 0) {
        local.best += r0;
    }
    job->partials[tid] = local;
}

int argmaxCompactRange(
    const CompactJointHead &head,
    const int8_t *q_hidden,
    float x_scale,
    int start_row,
    int row_count
) {
    if (row_count <= 0) return -1;
    if (row_count >= kCompactJointParallelMinRows) {
        ThreadPool *pool = p25_pool();
        const int nt = pool ? p25_pool_nthreads(pool) : 1;
        if (nt > 1 && nt <= kMaxParallelWorkers) {
            ArgmaxRangeResult partials[kMaxParallelWorkers];
            CompactArgmaxJob job{&head, q_hidden, x_scale, start_row, row_count, partials};
            p25_parallel(pool, compactArgmaxWorker, &job);
            int best = -1;
            float best_val = 0.0f;
            for (int t = 0; t < nt; ++t) {
                if (partials[t].best < 0) continue;
                if (best < 0 || partials[t].best_val > best_val) {
                    best = partials[t].best;
                    best_val = partials[t].best_val;
                }
            }
            return best;
        }
    }
    return argmaxCompactRangeSerial(head, q_hidden, x_scale, start_row, row_count).best;
}

bool windowDroppedOut(const float *samples, int len, const std::vector<P25Token> &tokens) {
    const int frame = P25_HOP_LEN * P25_SUB_FACTOR;
    const int min_gap = static_cast<int>(kDropoutSeconds * P25_SAMPLE_RATE);
    UniqueC<float> rms;
    float gate = 0.0f;
    int blocks = 0;
    bool found = false;
    int prev = 0;
    const int count = static_cast<int>(tokens.size());
    for (int i = 0; i <= count && !found; ++i) {
        int cur = i < count ? tokens[i].frame * frame : len;
        if (cur > len) cur = len;
        if (cur - prev >= min_gap) {
            if (!rms) {
                rms.reset(p25_block_rms(samples, len, P25_SAMPLE_RATE, &blocks));
                if (!rms) break;
                gate = p25_speech_gate(rms.get(), blocks);
                if (gate < 0.0f) break;
            }
            const float share = p25_speech_share(rms.get(), blocks, P25_SAMPLE_RATE, prev, cur, gate);
            if (share >= kDropoutSpeechMin && share <= kDropoutToneMax) {
                found = true;
            }
        }
        if (i < count) {
            prev = cur + (tokens[i].duration > 0 ? tokens[i].duration : 1) * frame;
        }
    }
    return found;
}

int transcribeWindowMasked(
    const P25Engine *engine,
    const float *samples,
    int start,
    int end,
    int depth,
    const uint8_t *allowed_mask,
    const CompactJointHead *compact_joint,
    std::string *joined
) {
    const int len = end - start;
    UniqueC<float> mel;
    int n_frames = 0;
    if (len >= P25_SUB_FACTOR * P25_HOP_LEN) {
        float *raw_mel = nullptr;
        if (p25_mel_spectrogram(samples + start, len, &raw_mel, &n_frames) != 0) return -1;
        mel.reset(raw_mel);
    }

    std::vector<P25Token> tokens;
    if (n_frames >= P25_SUB_FACTOR) {
        float *raw_enc = nullptr;
        int enc_frames = 0;
        const P25Model *model = p25_engine_model(engine);
        const int rc = p25_encoder(model, mel.get(), n_frames, &raw_enc, &enc_frames);
        mel.reset();
        if (rc != 0) return -1;
        UniqueC<float> enc_out(raw_enc);
        tokens = compact_joint
            ? greedyDecodeCompact(model, enc_out.get(), enc_frames, *compact_joint)
            : greedyDecodeMasked(model, enc_out.get(), enc_frames, allowed_mask);
    } else {
        mel.reset();
    }

    if (depth < kSplitMaxDepth &&
        len >= static_cast<int>(2.0 * kSplitMinSeconds * P25_SAMPLE_RATE) &&
        windowDroppedOut(samples + start, len, tokens)) {
        const int mid = start + p25_split_point(samples + start, len, P25_SAMPLE_RATE);
        if (transcribeWindowMasked(
                engine, samples, start, mid, depth + 1, allowed_mask, compact_joint, joined
            ) != 0) {
            return -1;
        }
        return transcribeWindowMasked(
            engine, samples, mid, end, depth + 1, allowed_mask, compact_joint, joined
        );
    }

    UniqueC<char> segment(p25_tokens_text(
        p25_engine_tokens(engine),
        tokens.empty() ? nullptr : tokens.data(),
        static_cast<int>(tokens.size())
    ));
    if (!segment) return -1;
    if (*segment.get()) {
        if (!joined->empty()) joined->push_back(' ');
        joined->append(segment.get());
    }
    return 0;
}

}  // namespace

bool isEnglishPhononPiece(const char *piece) {
    if (!piece || !*piece) return false;
    const auto *bytes = reinterpret_cast<const unsigned char *>(piece);
    size_t i = 0;
    // SentencePiece word-start marker U+2581 (▁, UTF-8 E2 96 81).
    if (bytes[0] == 0xE2 && bytes[1] == 0x96 && bytes[2] == 0x81) {
        i = 3;
    }
    while (bytes[i] != 0) {
        const unsigned char b = bytes[i];
        if (b >= 0x20 && b <= 0x7E) {
            ++i;
            continue;
        }
        // Allow right single quotation mark U+2019 (’, UTF-8 E2 80 99) for English contractions.
        if (b == 0xE2 && bytes[i + 1] == 0x80 && bytes[i + 2] == 0x99) {
            i += 3;
            continue;
        }
        return false;
    }
    return true;
}

void buildEnglishPhononMask(const P25Tokens *tokens, uint8_t mask[P25_VOCAB]) {
    std::memset(mask, 0, P25_VOCAB);
    for (int id = 0; id < P25_BLANK; ++id) {
        mask[id] = isEnglishPhononPiece(p25_tokens_piece(tokens, id)) ? 1 : 0;
    }
    mask[P25_UNK_ID] = 1;
    mask[P25_PAD_ID] = 1;
    mask[P25_EOS_ID] = 1;
    mask[P25_BLANK] = 1;
}

bool buildCompactJointHead(
    const float *head_w,
    const float *head_b,
    int vocab_size,
    int n_durations,
    int dim,
    const uint8_t *allowed_mask,
    CompactJointHead *out
) {
    if (!head_w || !head_b || !out || vocab_size < 0 || n_durations < 0 || dim <= 0) {
        return false;
    }
    try {
        CompactJointHead compact;
        compact.dim = dim;
        compact.duration_count = n_durations;

        compact.token_ids.reserve(static_cast<size_t>(vocab_size));
        for (int id = 0; id < vocab_size; ++id) {
            if (!allowed_mask || allowed_mask[id] != 0) {
                compact.token_ids.push_back(static_cast<int32_t>(id));
            }
        }
        compact.vocab_count = static_cast<int>(compact.token_ids.size());
        compact.total_rows = compact.vocab_count + n_durations;

        const size_t stride = static_cast<size_t>(dim);
        if (!compact.weights.allocate(static_cast<size_t>(compact.total_rows) * stride)) {
            return false;
        }
        compact.row_offsets.resize(static_cast<size_t>(compact.total_rows));
        compact.scales.resize(static_cast<size_t>(compact.total_rows));
        compact.biases.resize(static_cast<size_t>(compact.total_rows));

        for (int r = 0; r < compact.vocab_count; ++r) {
            const int orig = compact.token_ids[static_cast<size_t>(r)];
            quantizeRowSymmetric(
                head_w + static_cast<size_t>(orig) * stride,
                dim,
                compact.weights.data + static_cast<size_t>(r) * stride,
                &compact.scales[static_cast<size_t>(r)],
                &compact.row_offsets[static_cast<size_t>(r)]
            );
            compact.biases[static_cast<size_t>(r)] = head_b[orig];
        }

        for (int d = 0; d < n_durations; ++d) {
            const int src_row = vocab_size + d;
            const int dst_row = compact.vocab_count + d;
            quantizeRowSymmetric(
                head_w + static_cast<size_t>(src_row) * stride,
                dim,
                compact.weights.data + static_cast<size_t>(dst_row) * stride,
                &compact.scales[static_cast<size_t>(dst_row)],
                &compact.row_offsets[static_cast<size_t>(dst_row)]
            );
            compact.biases[static_cast<size_t>(dst_row)] = head_b[src_row];
        }

        *out = std::move(compact);
        return true;
    } catch (const std::bad_alloc &) {
        return false;
    }
}

bool buildCompactJointHead(
    const P25Model *model,
    const uint8_t *allowed_mask,
    CompactJointHead *out
) {
    if (!model) return false;
    return buildCompactJointHead(
        model->dec.head_w,
        model->dec.head_b,
        P25_VOCAB,
        P25_N_DURATIONS,
        P25_JOINT_DIM,
        allowed_mask,
        out
    );
}

CompactJointResult compactJointArgmax(
    const CompactJointHead &head,
    const float *enc_t,
    const float *dec_out
) {
    const int dim = head.dim;
    float stack_hidden[P25_JOINT_DIM];
    int8_t stack_q[P25_JOINT_DIM];
    std::vector<float> heap_hidden;
    std::vector<int8_t> heap_q;
    float *hidden = stack_hidden;
    int8_t *q_hidden = stack_q;
    if (dim > P25_JOINT_DIM) {
        heap_hidden.resize(static_cast<size_t>(dim));
        heap_q.resize(static_cast<size_t>(dim));
        hidden = heap_hidden.data();
        q_hidden = heap_q.data();
    }

    const float x_scale = computeReluAndQuantize(enc_t, dec_out, dim, hidden, q_hidden);

    int token_id = P25_BLANK;
    int duration_index = 0;
    if (!p25_is_finite(x_scale) || !(x_scale > 0.0f)) {
        if (head.vocab_count > 0) {
            const int best_compact = argmaxUnmasked(head.biases.data(), head.vocab_count);
            token_id = head.token_ids[static_cast<size_t>(best_compact)];
        }
        if (head.duration_count > 0) {
            duration_index = argmaxUnmasked(head.biases.data() + head.vocab_count, head.duration_count);
        }
        return CompactJointResult{token_id, duration_index};
    }

    if (head.vocab_count > 0) {
        const int best_compact = argmaxCompactRange(head, q_hidden, x_scale, 0, head.vocab_count);
        token_id = head.token_ids[static_cast<size_t>(best_compact)];
    }
    if (head.duration_count > 0) {
        duration_index = argmaxCompactRange(
            head, q_hidden, x_scale, head.vocab_count, head.duration_count
        );
    }
    return CompactJointResult{token_id, duration_index};
}

std::vector<P25Token> greedyDecodeMasked(
    const P25Model *model,
    const float *enc_out,
    int frames,
    const uint8_t *allowed_mask
) {
    LSTMState state{};
    std::vector<P25Token> tokens;
    if (frames <= 0) return tokens;
    tokens.reserve(static_cast<size_t>(frames) + 16);

    float dec_out[P25_JOINT_DIM];
    float logits[P25_N_LOGITS];
    p25_decoder_step(model, P25_BLANK, &state, dec_out);

    int t = 0;
    int symbols = 0;
    while (t < frames) {
        p25_joint(model, enc_out + static_cast<size_t>(t) * P25_JOINT_DIM, dec_out, logits);
        const int token = argmaxMasked(logits, P25_VOCAB, allowed_mask);
        int duration = kDurations[argmaxUnmasked(logits + P25_VOCAB, P25_N_DURATIONS)];

        if (token == P25_BLANK) {
            if (duration == 0) duration = 1;
        } else {
            tokens.push_back(P25Token{token, t, duration});
            p25_decoder_step(model, token, &state, dec_out);
            ++symbols;
            if (duration == 0 && symbols >= P25_MAX_SYMBOLS) duration = 1;
        }
        if (duration) symbols = 0;
        t += duration;
    }
    return tokens;
}

std::vector<P25Token> greedyDecodeCompact(
    const P25Model *model,
    const float *enc_out,
    int frames,
    const CompactJointHead &compact_joint
) {
    LSTMState state{};
    std::vector<P25Token> tokens;
    if (!model || !enc_out || frames <= 0 ||
        compact_joint.dim != P25_JOINT_DIM ||
        compact_joint.duration_count <= 0 ||
        compact_joint.duration_count > P25_N_DURATIONS) {
        return tokens;
    }
    tokens.reserve(static_cast<size_t>(frames) + 16);

    float dec_out[P25_JOINT_DIM];
    p25_decoder_step(model, P25_BLANK, &state, dec_out);

    int t = 0;
    int symbols = 0;
    while (t < frames) {
        const CompactJointResult step = compactJointArgmax(
            compact_joint,
            enc_out + static_cast<size_t>(t) * P25_JOINT_DIM,
            dec_out
        );
        const int token = step.token_id;
        int duration = kDurations[step.duration_index];

        if (token == P25_BLANK) {
            if (duration == 0) duration = 1;
        } else {
            tokens.push_back(P25Token{token, t, duration});
            p25_decoder_step(model, token, &state, dec_out);
            ++symbols;
            if (duration == 0 && symbols >= P25_MAX_SYMBOLS) duration = 1;
        }
        if (duration) symbols = 0;
        t += duration;
    }
    return tokens;
}

int transcribeMasked(
    const P25Engine *engine,
    const float *audio,
    int n_samples,
    int sample_rate,
    const uint8_t *allowed_mask,
    std::string *out_text,
    const CompactJointHead *compact_joint
) {
    if (!engine || !out_text || n_samples < 0 || sample_rate <= 0 || (n_samples > 0 && !audio)) {
        return -1;
    }
    try {
        out_text->clear();
        if (n_samples == 0) return 0;

        std::unique_ptr<float[]> cleaned;
        const float *samples = audio;
        bool has_non_finite = false;
        for (int i = 0; i < n_samples; ++i) {
            if (!p25_is_finite(audio[i])) {
                has_non_finite = true;
                break;
            }
        }
        if (has_non_finite) {
            cleaned.reset(new (std::nothrow) float[n_samples]);
            if (!cleaned) return -1;
            for (int i = 0; i < n_samples; ++i) {
                cleaned[i] = p25_is_finite(audio[i]) ? audio[i] : 0.0f;
            }
            samples = cleaned.get();
        }

        UniqueC<float> resampled;
        int count = n_samples;
        if (sample_rate != P25_SAMPLE_RATE) {
            float *raw_resampled = nullptr;
            const int rc = p25_resample(samples, n_samples, sample_rate, P25_SAMPLE_RATE, &raw_resampled, &count);
            cleaned.reset();
            if (rc != 0) return -1;
            resampled.reset(raw_resampled);
            samples = resampled.get();
        }

        P25Window *raw_windows = nullptr;
        const int n_windows = p25_plan_windows(samples, count, P25_SAMPLE_RATE, &raw_windows);
        UniqueC<P25Window> windows(raw_windows);
        if (count > 0 && n_windows == 0) return -1;

        int rc = 0;
        for (int i = 0; i < n_windows && rc == 0; ++i) {
            rc = transcribeWindowMasked(
                engine,
                samples,
                windows.get()[i].start,
                windows.get()[i].end,
                0,
                allowed_mask,
                compact_joint,
                out_text
            );
        }
        if (rc != 0) out_text->clear();
        return rc;
    } catch (const std::bad_alloc &) {
        out_text->clear();
        return -1;
    }
}

}  // namespace ghostterm
