package com.shenava.offlineasr.assistant

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.shenava.offlineasr.Asr
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors

/** Main-thread API. The caller obtains microphone permission and cancels when hidden. */
class CommandRecorder(
    context: Context,
    private val onPartial: (String) -> Unit,
    private val onFinal: (String) -> Unit,
    private val onError: (String) -> Unit,
) {
    private val assets = context.applicationContext.assets
    private val main = Handler(Looper.getMainLooper())
    private val mic = Executors.newSingleThreadExecutor()
    private val engine = Executors.newSingleThreadExecutor()
    private var active: Session? = null
    private var closed = false
    private var recognizer: OnlineRecognizer? = null // engine thread only
    private val unload = Runnable {
        engine.execute {
            recognizer?.release()
            recognizer = null
        }
    }

    private class Session {
        // At most 20 seconds of mono PCM, even if the model loads slowly.
        val frames = ArrayBlockingQueue<FloatArray>(LIMIT_SECONDS * 20 + 2)
        @Volatile var stopped = false
        @Volatile var aborted = false

        fun abort() {
            aborted = true
            frames.clear()
            frames.offer(END)
        }
    }

    fun start() {
        if (closed || active != null) return
        main.removeCallbacks(unload)
        val session = Session()
        active = session
        mic.execute {
            if (!session.aborted) runCatching { capture(session) }
                .onFailure { fail(session, "ضبط صدا ممکن نشد. دسترسی میکروفون را بررسی کنید.") }
        }
        engine.execute {
            if (!session.aborted) runCatching { recognize(session) }
                .onFailure { fail(session, "تشخیص گفتار ممکن نشد. دوباره تلاش کنید.") }
        }
    }

    fun stop() {
        active?.stopped = true
    }

    fun cancel() {
        val session = active ?: return
        active = null
        session.abort()
        main.postDelayed(unload, IDLE_MS)
    }

    fun close() {
        if (closed) return
        closed = true
        cancel()
        main.removeCallbacks(unload)
        unload.run() // Queued behind the last decode and stream release.
        mic.shutdown()
        engine.shutdown()
    }

    private fun finish(session: Session, callback: () -> Unit) {
        main.post {
            if (active === session) {
                active = null
                main.postDelayed(unload, IDLE_MS)
                callback()
            }
        }
    }

    private fun fail(session: Session, message: String) {
        session.abort()
        finish(session) { onError(message) }
    }

    @SuppressLint("MissingPermission")
    private fun capture(session: Session) {
        val mono = AudioFormat.CHANNEL_IN_MONO
        val pcm = AudioFormat.ENCODING_PCM_16BIT
        val minBytes = AudioRecord.getMinBufferSize(RATE, mono, pcm)
        check(minBytes > 0)
        val audio = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE, mono, pcm,
            maxOf(minBytes * 2, RATE * 2)
        )
        try {
            if (session.aborted) return
            audio.startRecording()
            check(audio.recordingState == AudioRecord.RECORDSTATE_RECORDING)
            val deadline = SystemClock.elapsedRealtime() + LIMIT_SECONDS * 1000L
            val buffer = ShortArray(RATE / 20)
            var used = 0
            var total = 0
            while (!session.aborted) {
                if (SystemClock.elapsedRealtime() >= deadline || total >= RATE * LIMIT_SECONDS) {
                    fail(session, "فرمان طولانی شد. لطفاً در کمتر از ۲۰ ثانیه دوباره بگویید.")
                    return
                }
                // Drain buffered audio on stop, including the last incomplete frame.
                val stopping = session.stopped
                val n = audio.read(buffer, used, buffer.size - used, AudioRecord.READ_NON_BLOCKING)
                check(n >= 0)
                total += n
                used += n
                val drained = stopping && n == 0
                if (used == buffer.size || (drained && used > 0)) {
                    check(session.frames.offer(FloatArray(used) { buffer[it] / 32768f }))
                    used = 0
                }
                if (drained) break
                if (n == 0) Thread.sleep(15)
            }
        } finally {
            audio.release()
        }
        if (!session.aborted) check(session.frames.offer(END))
    }

    private fun recognize(session: Session) {
        val model = recognizer ?: Asr.createOnlineRecognizer(assets, 2).also { recognizer = it }
        if (session.aborted) return
        val stream = model.createStream()
        try {
            var last = ""
            while (!session.aborted) {
                val frame = session.frames.take()
                if (session.aborted) return
                if (frame === END) {
                    // Flush the streaming encoder's right context after explicit stop only.
                    stream.acceptWaveform(FloatArray(RATE / 2), RATE)
                    stream.inputFinished()
                } else {
                    stream.acceptWaveform(frame, RATE)
                }
                var decoded = false
                while (!session.aborted && model.isReady(stream)) {
                    model.decode(stream)
                    decoded = true
                }
                if (session.aborted) return
                if (frame !== END && (!decoded || session.stopped)) continue
                val text = model.getResult(stream).text.trim()
                if (frame === END) {
                    finish(session) {
                        if (text.isBlank()) onError("صدایی تشخیص داده نشد. دوباره بگویید.")
                        else onFinal(text)
                    }
                    return
                }
                if (text != last && !session.stopped) {
                    last = text
                    main.post {
                        if (active === session && !session.aborted && !session.stopped) onPartial(text)
                    }
                }
            }
        } finally {
            stream.release()
        }
    }

    private companion object {
        const val RATE = Asr.SAMPLE_RATE
        const val LIMIT_SECONDS = 20
        const val IDLE_MS = 45_000L
        val END = FloatArray(0)
    }
}
