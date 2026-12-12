#pragma once
#include <vector>
namespace redux {
// Only for the SHA-256 verified CNRD v1 release. Input is mono 16 kHz.
std::vector<int> transcribe(const char *path, const std::vector<float> &pcm);
} // namespace redux
