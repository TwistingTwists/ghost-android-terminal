#ifndef GHOSTTERM_WHISTLE_ENGINE_H
#define GHOSTTERM_WHISTLE_ENGINE_H

#include <string>

// The pinned Cactus runtime keeps one model in process-global state, so these helpers are a
// thin C++ wrapper around its C API. Splitting them out of the JNI shim lets tools/whistle-probe
// exercise the same load and transcribe path as the app.

// Loads the pinned .cact weights. Returns false and fills `error` on failure.
bool whistle_open(const std::string& weights, std::string* error);

// Transcribes mono 16 kHz float PCM. Fills `json` with the runtime's JSON result.
bool whistle_transcribe(const float* pcm, int samples, std::string* json, std::string* error);

#endif
