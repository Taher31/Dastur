package com.shenava.offlineasr.assistant.ai

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.shenava.offlineasr.assistant.Plan
import java.time.LocalDateTime
import java.util.concurrent.Executors

/** Result of one model pass. The raw text never leaves this module except for settings diagnostics. */
sealed interface AnalyzeOutcome {
    data class Parsed(val plan: Plan, val raw: String, val millis: Long) : AnalyzeOutcome
    data class Unrecognized(val raw: String, val millis: Long) : AnalyzeOutcome
    data class Failed(val reason: String, val millis: Long = 0) : AnalyzeOutcome
    data object Cancelled : AnalyzeOutcome
}

/** Result of free-text generation (journal summary). */
data class SummaryOutcome(val text: String?, val error: String?, val millis: Long)

/**
 * App-scoped host for the local Qwen3-0.6B model.
 *
 * - the model is never loaded on the UI thread and never at app start; it loads on the first
 *   request that the rule engine cannot answer
 * - one request at a time on one worker thread; a second request is rejected instead of queued
 * - real cancellation and a hard deadline are passed down to the native loop
 * - the native model is freed after 3 minutes of idleness or when Android reports memory pressure
 */
object LlmHost {
    const val CONTEXT_SIZE = 1024
    const val MAX_TOKENS = 110
    const val SUMMARY_MAX_TOKENS = 160
    const val IDLE_UNLOAD_MS = 180_000L

    private const val TAG = "DasturLlm"
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "dastur-llm").apply { isDaemon = true }
    }
    private val main = Handler(Looper.getMainLooper())
    private val lock = Any()

    @Volatile private var store: ModelStore? = null
    private var handle = 0L // worker thread + lock
    @Volatile private var busy = false
    @Volatile private var cancelRequested = false

    private val idleUnload = Runnable { unloadIfIdle() }

    fun init(context: Context) {
        if (store == null) store = ModelStore(context.applicationContext)
    }

    fun store(): ModelStore? = store

    /** True when the native library for this ABI is loadable. */
    fun supported(): Boolean = LlmNative.load()

    val isBusy: Boolean get() = busy

    fun analyze(
        request: String,
        now: LocalDateTime = LocalDateTime.now(),
        timeoutMs: Long = 15_000L,
        onPhase: (String) -> Unit = {},
        onDone: (AnalyzeOutcome) -> Unit,
    ) {
        val model = store
        if (model == null) {
            onDone(AnalyzeOutcome.Failed("انبار مدل آماده نیست."))
            return
        }
        synchronized(lock) {
            if (busy) {
                onDone(AnalyzeOutcome.Failed("در حال تحلیل درخواست قبلی هستم."))
                return
            }
            busy = true
            cancelRequested = false
            main.removeCallbacks(idleUnload)
        }
        val started = SystemClock.elapsedRealtime()
        val phase: (String) -> Unit = { message -> main.post { if (busy) onPhase(message) } }
        worker.execute {
            var outcome: AnalyzeOutcome = AnalyzeOutcome.Failed("خطای نامشخص")
            try {
                outcome = run(model, request, now, timeoutMs, started, phase)
            } catch (t: Throwable) {
                outcome = AnalyzeOutcome.Failed(t.message ?: t.javaClass.simpleName)
            } finally {
                if (cancelRequested && outcome !is AnalyzeOutcome.Parsed) outcome = AnalyzeOutcome.Cancelled
                synchronized(lock) { busy = false }
                val finalOutcome = outcome
                main.post { onDone(finalOutcome) }
                main.removeCallbacks(idleUnload)
                if (handle != 0L) main.postDelayed(idleUnload, IDLE_UNLOAD_MS)
            }
        }
    }

    /**
     * Free-text generation for the journal summary («روزنگار امروز»). Uses the same worker,
     * busy flag, cancel(), deadline and idle-unload rules as [analyze].
     */
    fun summarize(
        notes: List<String>,
        dateLabel: String,
        timeoutMs: Long = 45_000L,
        onPhase: (String) -> Unit = {},
        onDone: (SummaryOutcome) -> Unit,
    ) {
        val model = store
        if (model == null) {
            onDone(SummaryOutcome(null, "انبار مدل آماده نیست.", 0))
            return
        }
        if (notes.isEmpty()) {
            onDone(SummaryOutcome(null, "یادداشتی برای خلاصه‌کردن نیست.", 0))
            return
        }
        synchronized(lock) {
            if (busy) {
                onDone(SummaryOutcome(null, "در حال پردازش درخواست قبلی هستم.", 0))
                return
            }
            busy = true
            cancelRequested = false
            main.removeCallbacks(idleUnload)
        }
        val started = SystemClock.elapsedRealtime()
        val phase: (String) -> Unit = { message -> main.post { if (busy) onPhase(message) } }
        worker.execute {
            var outcome = SummaryOutcome(null, "خطای نامشخص", 0)
            try {
                outcome = runSummary(model, notes, dateLabel, timeoutMs, started, phase)
            } catch (t: Throwable) {
                outcome = SummaryOutcome(null, t.message ?: t.javaClass.simpleName, SystemClock.elapsedRealtime() - started)
            } finally {
                if (cancelRequested && outcome.text == null) outcome = SummaryOutcome(null, "لغو شد.", outcome.millis)
                synchronized(lock) { busy = false }
                val finalOutcome = outcome
                main.post { onDone(finalOutcome) }
                main.removeCallbacks(idleUnload)
                if (handle != 0L) main.postDelayed(idleUnload, IDLE_UNLOAD_MS)
            }
        }
    }

    private fun runSummary(
        model: ModelStore,
        notes: List<String>,
        dateLabel: String,
        timeoutMs: Long,
        started: Long,
        phase: (String) -> Unit,
    ): SummaryOutcome {
        if (!LlmNative.load()) return SummaryOutcome(null, "کتابخانهٔ مدل محلی روی این نسخه در دسترس نیست.", 0)
        if (!model.installed()) {
            if (!model.bundled()) {
                return SummaryOutcome(null, "مدل هوش مصنوعی نصب نیست. از تنظیمات، فایل مدل Qwen را انتخاب کن.", 0)
            }
            phase("آماده‌سازی مدل داخلی (فقط بار اول)…")
            var last = -10
            model.ensureBundled { percent ->
                if (percent - last >= 10) {
                    last = percent
                    phase("کپی مدل داخلی: $percent٪")
                }
            }
        }
        if (cancelled()) return SummaryOutcome(null, "لغو شد.", SystemClock.elapsedRealtime() - started)
        var h = handle
        if (h == 0L) {
            phase("بارگذاری مدل محلی…")
            val threads = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(2, 4)
            h = LlmNative.nativeCreate(model.file.absolutePath, threads, CONTEXT_SIZE)
            if (h == 0L) return SummaryOutcome(null, "بارگذاری مدل ممکن نشد؛ حافظهٔ آزاد را بررسی کن.", 0)
            synchronized(lock) { handle = h }
        }
        if (cancelled()) return SummaryOutcome(null, "لغو شد.", SystemClock.elapsedRealtime() - started)
        val elapsed = SystemClock.elapsedRealtime() - started
        val budget = (timeoutMs - elapsed).coerceAtLeast(1_000L)
        phase("نوشتن خلاصه با مدل محلی…")
        val genStart = SystemClock.elapsedRealtime()
        val raw = LlmNative.nativeGenerate(h, LlmPrompt.summaryPrompt(notes, dateLabel), "", SUMMARY_MAX_TOKENS, budget)
        val millis = SystemClock.elapsedRealtime() - started
        Log.i(TAG, "summary: ${SystemClock.elapsedRealtime() - genStart} ms, chars=${raw.length}")
        if (cancelled()) return SummaryOutcome(null, "لغو شد.", millis)
        val text = raw.trim()
        if (text.isEmpty()) return SummaryOutcome(null, "مدل پاسخی نداد یا زمان تمام شد.", millis)
        return SummaryOutcome(text, null, millis)
    }

    /** Stops a running request at the next token. Safe to call from the UI thread. */
    fun cancel() {
        synchronized(lock) {
            if (!busy) return
            cancelRequested = true
            if (handle != 0L) runCatching { LlmNative.nativeCancel(handle) }
        }
    }

    /** Frees the native model now (if idle), then reports completion on the main thread. */
    fun release(onDone: () -> Unit = {}) {
        worker.execute {
            synchronized(lock) {
                if (!busy && handle != 0L) {
                    val h = handle
                    handle = 0L
                    runCatching { LlmNative.nativeFree(h) }
                }
            }
            main.post { onDone() }
        }
    }

    /** Frees the native model if nothing is running. Called on idle timeout and memory pressure. */
    fun unloadIfIdle() {
        worker.execute {
            synchronized(lock) {
                if (busy || handle == 0L) return@synchronized
                val h = handle
                handle = 0L
                runCatching { LlmNative.nativeFree(h) }
            }
        }
    }

    private fun cancelled() = cancelRequested

    private fun run(
        model: ModelStore,
        request: String,
        now: LocalDateTime,
        timeoutMs: Long,
        started: Long,
        phase: (String) -> Unit,
    ): AnalyzeOutcome {
        if (!LlmNative.load()) return AnalyzeOutcome.Failed("کتابخانهٔ مدل محلی روی این نسخه در دسترس نیست.")
        if (!model.installed()) {
            if (!model.bundled()) {
                return AnalyzeOutcome.Failed("مدل هوش مصنوعی نصب نیست. از تنظیمات، فایل مدل Qwen را انتخاب کن.")
            }
            phase("آماده‌سازی مدل داخلی (فقط بار اول)…")
            var last = -10
            model.ensureBundled { percent ->
                if (percent - last >= 10) {
                    last = percent
                    phase("کپی مدل داخلی: $percent٪")
                }
            }
            Log.i(TAG, "bundled model prepared in ${SystemClock.elapsedRealtime() - started} ms")
        }
        if (cancelled()) return AnalyzeOutcome.Cancelled

        var h = handle
        if (h == 0L) {
            phase("بارگذاری مدل محلی…")
            val threads = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(2, 4)
            val loadStart = SystemClock.elapsedRealtime()
            h = LlmNative.nativeCreate(model.file.absolutePath, threads, CONTEXT_SIZE)
            Log.i(TAG, "model loaded in ${SystemClock.elapsedRealtime() - loadStart} ms, threads=$threads, handle=$h")
            if (h == 0L) return AnalyzeOutcome.Failed("بارگذاری مدل ممکن نشد؛ حافظهٔ آزاد را بررسی کن.")
            synchronized(lock) { handle = h }
        }
        if (cancelled()) return AnalyzeOutcome.Cancelled

        val elapsed = SystemClock.elapsedRealtime() - started
        val budget = (timeoutMs - elapsed).coerceAtLeast(1_000L)
        phase("کمی صبر کن…")
        val prompt = LlmPrompt.build(request)
        val genStart = SystemClock.elapsedRealtime()
        val raw = LlmNative.nativeGenerate(h, prompt, LlmPrompt.GRAMMAR, MAX_TOKENS, budget)
        val genMs = SystemClock.elapsedRealtime() - genStart
        val millis = SystemClock.elapsedRealtime() - started
        Log.i(TAG, "generate: $genMs ms (total $millis ms, budget $budget ms), chars=${raw.length}, raw=$raw")
        if (cancelled()) return AnalyzeOutcome.Cancelled
        val text = raw.trim()
        if (text.isEmpty()) return AnalyzeOutcome.Failed("مدل پاسخی نداد یا زمان تمام شد.", millis)
        val plan = PlanJson.decode(text, now, request)
        return if (plan != null) AnalyzeOutcome.Parsed(plan, text, millis)
        else AnalyzeOutcome.Unrecognized(text, millis)
    }
}

/** User-facing switch for model analysis; rules always stay on. */
object AiPrefs {
    private const val FILE = "ai_prefs"
    private const val KEY_ENABLED = "enabled"

    fun enabled(context: Context): Boolean =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, true)

    fun setEnabled(context: Context, value: Boolean) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putBoolean(KEY_ENABLED, value).apply()
    }
}
