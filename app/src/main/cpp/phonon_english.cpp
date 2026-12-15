#include "phonon_english.h"

#include <cstdlib>
#include <cstring>
#include <memory>
#include <new>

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
        tokens = greedyDecodeMasked(model, enc_out.get(), enc_frames, allowed_mask);
    } else {
        mel.reset();
    }

    if (depth < kSplitMaxDepth &&
        len >= static_cast<int>(2.0 * kSplitMinSeconds * P25_SAMPLE_RATE) &&
        windowDroppedOut(samples + start, len, tokens)) {
        const int mid = start + p25_split_point(samples + start, len, P25_SAMPLE_RATE);
        if (transcribeWindowMasked(engine, samples, start, mid, depth + 1, allowed_mask, joined) != 0) {
            return -1;
        }
        return transcribeWindowMasked(engine, samples, mid, end, depth + 1, allowed_mask, joined);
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

int transcribeMasked(
    const P25Engine *engine,
    const float *audio,
    int n_samples,
    int sample_rate,
    const uint8_t *allowed_mask,
    std::string *out_text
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
                engine, samples, windows.get()[i].start, windows.get()[i].end, 0, allowed_mask, out_text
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
