#include "llm_core.h"

#include <algorithm>
#include <atomic>
#include <thread>
#include <vector>

#include "llama.h"

namespace llm {

static llama_model *g_model = nullptr;
static llama_context *g_ctx = nullptr;
static int g_nctx = 0;
static std::atomic<bool> g_cancel{false};

void init(const std::string &backendDir) {
    if (!backendDir.empty()) ggml_backend_load_all_from_path(backendDir.c_str());
    llama_backend_init();
}

void unload() {
    if (g_ctx) { llama_free(g_ctx); g_ctx = nullptr; }
    if (g_model) { llama_model_free(g_model); g_model = nullptr; }
}

std::string load(const std::string &modelPath, int nCtx) {
    unload();
    llama_model_params mp = llama_model_default_params();
    mp.n_gpu_layers = 0;
    g_model = llama_model_load_from_file(modelPath.c_str(), mp);
    if (!g_model) return "Can't read the model file";

    int cores = (int) std::thread::hardware_concurrency();
    int threads = std::max(2, std::min(4, cores > 0 ? cores / 2 : 2));
    llama_context_params cp = llama_context_default_params();
    cp.n_ctx = (uint32_t) nCtx;
    cp.n_batch = 512;
    cp.n_ubatch = 512;
    cp.n_threads = threads;
    cp.n_threads_batch = threads;
    g_ctx = llama_init_from_model(g_model, cp);
    if (!g_ctx) {
        llama_model_free(g_model);
        g_model = nullptr;
        return "Not enough memory to start the model";
    }
    g_nctx = nCtx;
    return "";
}

void cancel() { g_cancel = true; }

static bool validUtf8(const std::string &s) {
    size_t i = 0, n = s.size();
    while (i < n) {
        unsigned char c = (unsigned char) s[i];
        size_t len = c < 0x80 ? 1 : (c >> 5) == 0x6 ? 2 : (c >> 4) == 0xE ? 3 : (c >> 3) == 0x1E ? 4 : 0;
        if (len == 0 || i + len > n) return false;
        for (size_t k = 1; k < len; k++) if (((unsigned char) s[i + k] & 0xC0) != 0x80) return false;
        i += len;
    }
    return true;
}

static std::string pieceOf(const llama_vocab *vocab, llama_token t) {
    char buf[256];
    int n = llama_token_to_piece(vocab, t, buf, sizeof(buf), 0, false);
    if (n < 0) {
        std::string big((size_t) -n, '\0');
        n = llama_token_to_piece(vocab, t, &big[0], (int) big.size(), 0, false);
        return n > 0 ? big.substr(0, (size_t) n) : "";
    }
    return std::string(buf, (size_t) n);
}

/** ChatML-style prompt, which is what LFM2 models (and most small chat models) use. */
static std::string buildPrompt(const std::string &system, const std::string &user) {
    const char *tmpl = llama_model_chat_template(g_model, nullptr);
    if (tmpl && std::string(tmpl).find("<|im_start|>") == std::string::npos) {
        // Some other chat format: let llama.cpp apply the model's own template.
        llama_chat_message msgs[2] = {{"system", system.c_str()}, {"user", user.c_str()}};
        std::vector<char> buf(system.size() + user.size() + 512);
        int n = llama_chat_apply_template(tmpl, msgs, 2, true, buf.data(), (int) buf.size());
        if (n > (int) buf.size()) {
            buf.resize((size_t) n);
            n = llama_chat_apply_template(tmpl, msgs, 2, true, buf.data(), (int) buf.size());
        }
        if (n > 0) return std::string(buf.data(), (size_t) n);
    }
    return "<|startoftext|><|im_start|>system\n" + system + "<|im_end|>\n<|im_start|>user\n" + user +
           "<|im_end|>\n<|im_start|>assistant\n";
}

std::string generate(const std::string &system, const std::string &user, int maxNew, float temp,
                     const std::function<bool(const std::string &)> &onPiece) {
    if (!g_model || !g_ctx) return "Model is not loaded";
    g_cancel = false;
    const llama_vocab *vocab = llama_model_get_vocab(g_model);

    std::string prompt = buildPrompt(system, user);
    std::vector<llama_token> toks(prompt.size() + 16);
    int n = llama_tokenize(vocab, prompt.c_str(), (int) prompt.size(), toks.data(), (int) toks.size(), false, true);
    if (n < 0) {
        toks.resize((size_t) -n);
        n = llama_tokenize(vocab, prompt.c_str(), (int) prompt.size(), toks.data(), (int) toks.size(), false, true);
    }
    if (n <= 0) return "Can't read the text";
    toks.resize((size_t) n);
    if (n + maxNew + 4 > g_nctx) return "The page is too long for the model";

    llama_memory_clear(llama_get_memory(g_ctx), true);

    // Prompt, in chunks.
    const int chunk = 512;
    for (int i = 0; i < n; i += chunk) {
        if (g_cancel) return "";
        int c = std::min(chunk, n - i);
        if (llama_decode(g_ctx, llama_batch_get_one(toks.data() + i, c)) != 0) return "The model failed on this page";
    }

    llama_sampler *smpl = llama_sampler_chain_init(llama_sampler_chain_default_params());
    llama_sampler_chain_add(smpl, llama_sampler_init_penalties(128, 1.1f, 0.0f, 0.0f));
    if (temp <= 0.0f) {
        llama_sampler_chain_add(smpl, llama_sampler_init_greedy());
    } else {
        llama_sampler_chain_add(smpl, llama_sampler_init_top_k(40));
        llama_sampler_chain_add(smpl, llama_sampler_init_temp(temp));
        llama_sampler_chain_add(smpl, llama_sampler_init_dist(1234));
    }

    std::string err, pending;
    for (int i = 0; i < maxNew && !g_cancel; i++) {
        llama_token t = llama_sampler_sample(smpl, g_ctx, -1);
        if (llama_vocab_is_eog(vocab, t)) break;
        pending += pieceOf(vocab, t);
        if (pending.find("<|im_end|>") != std::string::npos) break;
        if (validUtf8(pending)) {
            if (!pending.empty() && !onPiece(pending)) break;
            pending.clear();
        }
        if (llama_decode(g_ctx, llama_batch_get_one(&t, 1)) != 0) { err = "The model stopped unexpectedly"; break; }
    }
    llama_sampler_free(smpl);
    return err;
}

} // namespace llm
