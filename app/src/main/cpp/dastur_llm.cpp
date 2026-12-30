// Dastur local text model bridge (llama.cpp b13805, CPU, grammar-constrained greedy decoding).
// One Engine per handle; one thread drives nativeGenerate, another thread may call nativeCancel.

#include <jni.h>

#include <android/log.h>
#include <sched.h>
#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <exception>
#include <mutex>
#include <string>
#include <vector>

#include "llama.h"

namespace {

constexpr int kBatchChunk = 512;
constexpr const char * kLogTag = "DasturLlmNative";

/**
 * big.LITTLE phones otherwise schedule compute threads on the little cores (about 5-10x slower).
 * Pinning the calling thread makes the llama.cpp worker threads inherit the big-core mask.
 * Returns the number of pinned cores, or 0 when nothing could be pinned.
 */
long read_sysfs_long(const char * path) {
    FILE * f = fopen(path, "r");
    if (f == nullptr) return 0;
    long value = 0;
    if (fscanf(f, "%ld", &value) != 1) value = 0;
    fclose(f);
    return value;
}

int pin_to_big_cores() {
    const int n = static_cast<int>(sysconf(_SC_NPROCESSORS_CONF));
    if (n <= 0 || n > CPU_SETSIZE) return 0;
    // cpu_capacity (EAS) is world-readable on Samsung/Pixel; max-freq is the fallback.
    std::vector<long> weight(static_cast<size_t>(n), 0);
    long top = 0;
    for (int i = 0; i < n; ++i) {
        char path[160];
        snprintf(path, sizeof(path), "/sys/devices/system/cpu/cpu%d/cpu_capacity", i);
        long v = read_sysfs_long(path);
        if (v <= 0) {
            snprintf(path, sizeof(path), "/sys/devices/system/cpu/cpu%d/cpufreq/cpuinfo_max_freq", i);
            v = read_sysfs_long(path);
        }
        if (v <= 0) {
            snprintf(path, sizeof(path), "/sys/devices/system/cpu/cpu%d/cpufreq/scaling_max_freq", i);
            v = read_sysfs_long(path);
        }
        weight[static_cast<size_t>(i)] = v;
        if (v > top) top = v;
    }
    if (top <= 0) {
        __android_log_print(ANDROID_LOG_INFO, kLogTag, "cpu pinning: no capacity info, leaving scheduler free");
        return 0;
    }

    cpu_set_t set;
    CPU_ZERO(&set);
    int count = 0;
    char summary[128];
    size_t used = 0;
    for (int i = 0; i < n; ++i) {
        const long v = weight[static_cast<size_t>(i)];
        // Prime + performance cores are within 75% of the fastest core on current phones.
        if (v > 0 && v * 100 >= top * 75) {
            CPU_SET(i, &set);
            ++count;
        }
        if (used + 12 < sizeof(summary)) {
            used += static_cast<size_t>(snprintf(summary + used, sizeof(summary) - used, "%ld ", v));
        }
    }
    if (count == 0) return 0;
    if (sched_setaffinity(0, sizeof(set), &set) != 0) {
        __android_log_print(ANDROID_LOG_INFO, kLogTag, "cpu pinning: setaffinity failed (weights: %s)", summary);
        return 0;
    }
    __android_log_print(ANDROID_LOG_INFO, kLogTag, "cpu pinning: %d of %d cores, weights: %s", count, n, summary);
    return count;
}

struct Engine {
    llama_model * model = nullptr;
    llama_context * ctx = nullptr;
    const llama_vocab * vocab = nullptr;
    std::atomic<bool> cancel{false};
    std::mutex mu;
    int n_ctx = 0;
};

std::once_flag g_backend_once;

std::string to_std(JNIEnv * env, jstring s) {
    if (s == nullptr) return {};
    const char * chars = env->GetStringUTFChars(s, nullptr);
    if (chars == nullptr) return {};
    std::string out(chars);
    env->ReleaseStringUTFChars(s, chars);
    return out;
}

long long now_ms() {
    using namespace std::chrono;
    return duration_cast<milliseconds>(steady_clock::now().time_since_epoch()).count();
}

std::string token_piece(const llama_vocab * vocab, llama_token token) {
    char buf[256];
    int n = llama_token_to_piece(vocab, token, buf, static_cast<int>(sizeof(buf)), 0, false);
    if (n >= 0) return std::string(buf, static_cast<size_t>(n));
    // Negative: buffer too small; retry with the required size.
    std::vector<char> big(static_cast<size_t>(-n));
    n = llama_token_to_piece(vocab, token, big.data(), static_cast<int>(big.size()), 0, false);
    if (n < 0) return {};
    return std::string(big.data(), static_cast<size_t>(n));
}

/** One llama_process call over a contiguous token span starting at position [pos]. */
int32_t decode_span(
    Engine * engine, llama_batch_ext * batch, const llama_token * tokens, int count, llama_pos pos,
    bool output_last) {
    llama_batch_ext_clear(batch);
    for (int i = 0; i < count; ++i) {
        const int32_t idx = llama_batch_ext_add_token(batch, /*seq_id=*/0, tokens[i]);
        if (idx < 0) return -1;
        llama_pos p = pos + i;
        llama_batch_ext_set_pos(batch, idx, &p);
        llama_batch_ext_set_output_logits(batch, idx, output_last && i == count - 1);
    }
    return llama_process(engine->ctx, LLAMA_PROCESS_TYPE_DECODE, batch);
}

} // namespace

extern "C" JNIEXPORT jstring JNICALL
Java_com_shenava_offlineasr_assistant_ai_LlmNative_nativeVersion(JNIEnv * env, jobject) {
    std::string info = "llama.cpp b13805 (CPU)";
    if (const char * sys = llama_print_system_info()) {
        info += " | ";
        info += sys;
    }
    return env->NewStringUTF(info.c_str());
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_shenava_offlineasr_assistant_ai_LlmNative_nativeCreate(
    JNIEnv * env, jobject, jstring modelPath, jint threads, jint contextSize) {
    std::call_once(g_backend_once, [] { llama_backend_init(); });
    const std::string path = to_std(env, modelPath);
    if (path.empty() || threads <= 0 || contextSize <= 0) return 0;

    // Pin this worker thread (and the llama.cpp threads it spawns later) to the big cores.
    const int big = pin_to_big_cores();
    const int useThreads = big > 0 ? std::min(big, 8) : static_cast<int>(threads);
    __android_log_print(ANDROID_LOG_INFO, kLogTag, "cpu pinning: %d big cores, using %d threads",
                        big, useThreads);

    llama_model_params mp = llama_model_default_params();
    mp.n_gpu_layers = 0; // CPU only until acceleration is measured to help.
    llama_model * model = llama_model_load_from_file(path.c_str(), mp);
    if (model == nullptr) return 0;

    llama_context_params cp = llama_context_default_params();
    cp.n_ctx = static_cast<uint32_t>(contextSize);
    cp.n_batch = kBatchChunk;
    cp.n_ubatch = kBatchChunk;
    cp.n_threads = useThreads;
    cp.n_threads_batch = useThreads;
    cp.no_perf = true;
    llama_context * ctx = llama_init_from_model(model, cp);
    if (ctx == nullptr) {
        llama_model_free(model);
        return 0;
    }
    const llama_vocab * vocab = llama_model_get_vocab(model);
    if (vocab == nullptr) {
        llama_free(ctx);
        llama_model_free(model);
        return 0;
    }
    auto * engine = new Engine();
    engine->model = model;
    engine->ctx = ctx;
    engine->vocab = vocab;
    engine->n_ctx = contextSize;
    return reinterpret_cast<jlong>(engine);
}

extern "C" JNIEXPORT void JNICALL
Java_com_shenava_offlineasr_assistant_ai_LlmNative_nativeCancel(JNIEnv *, jobject, jlong handle) {
    auto * engine = reinterpret_cast<Engine *>(handle);
    if (engine != nullptr) engine->cancel.store(true);
}

extern "C" JNIEXPORT void JNICALL
Java_com_shenava_offlineasr_assistant_ai_LlmNative_nativeFree(JNIEnv *, jobject, jlong handle) {
    auto * engine = reinterpret_cast<Engine *>(handle);
    if (engine == nullptr) return;
    llama_free(engine->ctx);
    llama_model_free(engine->model);
    delete engine;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_shenava_offlineasr_assistant_ai_LlmNative_nativeGenerate(
    JNIEnv * env, jobject, jlong handle, jstring promptJ, jstring grammarJ, jint maxTokens, jlong deadlineMillis) {
    auto * engine = reinterpret_cast<Engine *>(handle);
    if (engine == nullptr) return env->NewStringUTF("");
    std::lock_guard<std::mutex> guard(engine->mu);
    engine->cancel.store(false);

    const std::string prompt = to_std(env, promptJ);
    // An empty grammar means free-form text generation (used for the journal summary);
    // otherwise decoding is constrained to the single JSON object that the grammar describes.
    const std::string grammarText = to_std(env, grammarJ);
    if (prompt.empty() || maxTokens <= 0 || deadlineMillis <= 0) {
        return env->NewStringUTF("");
    }
    const long long deadline = now_ms() + deadlineMillis;

    // Fresh context for every request so one conversation cannot leak into the next.
    llama_memory_clear(llama_get_memory(engine->ctx), true);

    // Tokenize the prompt (special tokens parsed, no automatic BOS: ChatML carries its own).
    const int32_t needed =
        -llama_tokenize(engine->vocab, prompt.data(), static_cast<int32_t>(prompt.size()), nullptr, 0, false, true);
    if (needed <= 0) return env->NewStringUTF("");
    std::vector<llama_token> tokens(static_cast<size_t>(needed));
    if (llama_tokenize(engine->vocab, prompt.data(), static_cast<int32_t>(prompt.size()), tokens.data(), needed,
                       false, true) < 0) {
        return env->NewStringUTF("");
    }

    // Keep room for the answer even when the prompt is long: drop the oldest tokens (never the
    // trailing ChatML header, which is what actually instructs the model).
    const int32_t room = engine->n_ctx - maxTokens - 8;
    if (room <= 0) return env->NewStringUTF("");
    if (needed > room) {
        tokens.erase(tokens.begin(), tokens.begin() + (needed - room));
    }
    const int32_t n_prompt = static_cast<int32_t>(tokens.size());

    llama_batch_ext * batch = llama_batch_ext_init(engine->ctx);
    if (batch == nullptr) return env->NewStringUTF("");

    std::string out;
    try {
        const long long t_prefill = now_ms();
        int32_t status = 0;
        for (int32_t offset = 0; offset < n_prompt; offset += kBatchChunk) {
            const int32_t count = std::min<int32_t>(kBatchChunk, n_prompt - offset);
            const bool last = offset + count == n_prompt;
            status = decode_span(engine, batch, tokens.data() + offset, count, offset, last);
            if (status != 0 || engine->cancel.load()) break;
        }
        const long long prefill_ms = now_ms() - t_prefill;
        __android_log_print(ANDROID_LOG_INFO, kLogTag, "prefill: %d tokens in %lld ms", n_prompt, prefill_ms);
        if (status != 0 || engine->cancel.load()) {
            llama_batch_ext_free(batch);
            engine->cancel.store(false);
            return env->NewStringUTF("");
        }

        llama_sampler_chain_params sp = llama_sampler_chain_default_params();
        sp.no_perf = true;
        llama_sampler * chain = llama_sampler_chain_init(sp);
        if (chain == nullptr) {
            llama_batch_ext_free(batch);
            return env->NewStringUTF("");
        }
        // The grammar is applied first; greedy then picks the best token the grammar still allows.
        // Without a grammar (free text), greedy alone drives decoding.
        if (!grammarText.empty()) {
            llama_sampler * grammar = llama_sampler_init_grammar(engine->vocab, grammarText.c_str(), "root");
            if (grammar == nullptr) {
                llama_sampler_free(chain);
                llama_batch_ext_free(batch);
                return env->NewStringUTF("");
            }
            llama_sampler_chain_add(chain, grammar);
        }
        llama_sampler_chain_add(chain, llama_sampler_init_greedy());

        out.reserve(1024);
        const long long t_gen = now_ms();
        int32_t produced = 0;
        long long sample_ms = 0;
        llama_pos pos = static_cast<llama_pos>(n_prompt);
        for (int32_t i = 0; i < maxTokens; ++i) {
            if (engine->cancel.load() || now_ms() >= deadline) break;
            const long long t_s = now_ms();
            // llama_sampler_sample() applies the chain and accepts the sampled token itself;
            // calling llama_sampler_accept() again would advance the grammar twice and abort.
            llama_token id = llama_sampler_sample(chain, engine->ctx, -1);
            sample_ms += now_ms() - t_s;
            if (id < 0 || llama_vocab_is_eog(engine->vocab, id)) break;
            out += token_piece(engine->vocab, id);
            produced++;
            if (i + 1 >= maxTokens) break;
            status = decode_span(engine, batch, &id, 1, pos, true);
            pos += 1;
            if (status != 0) break;
        }
        __android_log_print(ANDROID_LOG_INFO, kLogTag,
                            "generate: %d tokens in %lld ms (sampling %lld ms, decode %lld ms)",
                            produced, now_ms() - t_gen, sample_ms, now_ms() - t_gen - sample_ms);
        llama_sampler_free(chain);
    } catch (const std::exception &) {
        // Never let a llama.cpp runtime_error abort the app: return what was generated so far.
        out.clear();
    } catch (...) {
        out.clear();
    }
    llama_batch_ext_free(batch);
    engine->cancel.store(false);
    return env->NewStringUTF(out.c_str());
}
