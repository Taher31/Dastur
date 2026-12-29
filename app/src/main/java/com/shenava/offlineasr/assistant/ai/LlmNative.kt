package com.shenava.offlineasr.assistant.ai

/**
 * JNI bridge to the bundled llama.cpp build (`libdastur_llm.so`, CPU only).
 *
 * The C++ side is a thin wrapper: model + context handle, grammar-constrained greedy decoding,
 * a per-handle cancel flag and a steady-clock deadline. One handle is driven by one thread.
 */
object LlmNative {
    @Volatile private var loaded = false

    /** Loads the native library once. False means this ABI/build has no local model runtime. */
    fun load(): Boolean {
        if (loaded) return true
        synchronized(this) {
            if (loaded) return true
            loaded = runCatching { System.loadLibrary("dastur_llm") }.isSuccess
        }
        return loaded
    }

    /** llama.cpp build number and backend description, e.g. "b13805 / arm64". */
    external fun nativeVersion(): String

    /**
     * Loads a GGUF model and creates a context. [contextSize] is the KV cache size in tokens.
     * Returns 0 on failure.
     */
    external fun nativeCreate(modelPath: String, threads: Int, contextSize: Int): Long

    /**
     * Runs prompt decoding and grammar-constrained greedy generation.
     * Returns the generated text (possibly partial when cancelled or timed out, or empty on error).
     */
    external fun nativeGenerate(
        handle: Long,
        prompt: String,
        grammar: String,
        maxTokens: Int,
        deadlineMillis: Long,
    ): String

    /** Asks a running [nativeGenerate] on this handle to stop at the next token. */
    external fun nativeCancel(handle: Long)

    /** Frees the context and model. Invalidates [handle]. */
    external fun nativeFree(handle: Long)
}
