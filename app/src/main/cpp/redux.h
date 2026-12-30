#pragma once
#include <vector>
namespace redux {
class Model;

// Only for the SHA-256 verified CNRD v1 release. Input is mono 16 kHz.
Model *open(const char *path);
void close(Model *model);
std::vector<int> transcribe(Model *model, const std::vector<float> &pcm);
std::vector<int> transcribe(const char *path, const std::vector<float> &pcm);
} // namespace redux
