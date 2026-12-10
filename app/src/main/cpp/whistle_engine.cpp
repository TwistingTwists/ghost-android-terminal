#include "whistle_engine.h"

#include <cstdio>
#include <vector>

#include "cactus.h"

namespace {

constexpr long kMaximumWeightsBytes = 512L * 1024 * 1024;
constexpr int kResultCapacity = 1 << 20;

bool loaded = false;

std::string last_error(const char* fallback) {
    const char* message = cactus_last_error();
    return message && *message ? std::string(message) : std::string(fallback);
}

}  // namespace

bool whistle_open(const std::string& weights, std::string* error) {
    FILE* file = std::fopen(weights.c_str(), "rb");
    if (!file) {
        *error = "Could not open the Whistle model.";
        return false;
    }
    if (std::fseek(file, 0, SEEK_END) != 0) {
        std::fclose(file);
        *error = "Could not read the Whistle model.";
        return false;
    }
    const long size = std::ftell(file);
    if (size <= 0 || size > kMaximumWeightsBytes) {
        std::fclose(file);
        *error = "The Whistle model has the wrong size.";
        return false;
    }
    std::rewind(file);
    std::vector<unsigned char> bytes(static_cast<size_t>(size));
    const size_t read = std::fread(bytes.data(), 1, bytes.size(), file);
    std::fclose(file);
    if (read != bytes.size()) {
        *error = "Could not read the Whistle model.";
        return false;
    }
    // cactus_load copies what it needs; the file buffer can go away immediately.
    if (cactus_load(bytes.data(), static_cast<unsigned long long>(bytes.size())) != 0) {
        *error = last_error("The Whistle model could not be loaded.");
        return false;
    }
    loaded = true;
    return true;
}

bool whistle_transcribe(const float* pcm, int samples, std::string* json, std::string* error) {
    if (!loaded) {
        *error = "Whistle is not loaded.";
        return false;
    }
    json->clear();
    if (!pcm || samples <= 0) return true;
    std::vector<char> result(kResultCapacity, '\0');
    const int status = cactus_transcribe(
        pcm, samples, nullptr, nullptr, 0, result.data(), kResultCapacity
    );
    if (status < 0) {
        *error = last_error("Whistle could not transcribe the recording.");
        return false;
    }
    result[kResultCapacity - 1] = '\0';
    *json = std::string(result.data());
    return true;
}
