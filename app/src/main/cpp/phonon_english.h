#ifndef GHOSTTERM_PHONON_ENGLISH_H
#define GHOSTTERM_PHONON_ENGLISH_H

#include <cstdint>
#include <string>
#include <vector>

extern "C" {
#include "phonon25.h"
}

namespace ghostterm {

/** True when a SentencePiece piece is safe for English-only decoding (ASCII plus apostrophe). */
bool isEnglishPhononPiece(const char *piece);

/** Populates an 8193-entry mask allowing blank/special ids and ASCII/English SentencePiece pieces. */
void buildEnglishPhononMask(const P25Tokens *tokens, uint8_t mask[P25_VOCAB]);

/** Greedy TDT decode skipping any token whose mask entry is 0. */
std::vector<P25Token> greedyDecodeMasked(
    const P25Model *model,
    const float *enc_out,
    int frames,
    const uint8_t *allowed_mask
);

/** Transcribes mono PCM float32 samples with an optional token allow-mask. Returns 0 on success. */
int transcribeMasked(
    const P25Engine *engine,
    const float *audio,
    int n_samples,
    int sample_rate,
    const uint8_t *allowed_mask,
    std::string *out_text
);

}  // namespace ghostterm

#endif  // GHOSTTERM_PHONON_ENGLISH_H
