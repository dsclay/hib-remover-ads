#pragma once
#include <functional>
#include <string>

// Small wrapper around llama.cpp: load one GGUF model, stream a chat reply.
namespace llm {

/** Call once, before load. dir = folder holding the ggml backend libraries (may be empty). */
void init(const std::string &backendDir);

/** Returns "" on success, else an error message. */
std::string load(const std::string &modelPath, int nCtx);

/**
 * Streams the model's reply to the callback (which returns false to stop).
 * Returns "" on success, else an error message.
 */
std::string generate(const std::string &system, const std::string &user, int maxNew, float temp,
                     const std::function<bool(const std::string &)> &onPiece);

/** Makes a running generate() stop soon. */
void cancel();

void unload();

} // namespace llm
