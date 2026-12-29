package com.shenava.offlineasr

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * Band-limited (windowed-sinc, Blackman) streaming resampler for mono float audio.
 *
 * The filter is an exact rational polyphase FIR (up = outRate / gcd, down = inRate / gcd),
 * so the output is independent of how the caller splits the input into chunks.
 * Only the small filter overlap is kept between calls, which keeps memory flat for long files.
 */
class StreamingResampler(inRate: Int, private val outRate: Int = 16000) {

    private val up: Int
    private val down: Int
    private val halfWidth = 24
    private val taps = 2 * halfWidth
    private val kernel: FloatArray // up phases × taps, each phase normalized to unity DC gain

    private var history: FloatArray = FloatArray(0)
    private var inBase: Long = 0   // global input index of history[0]
    private var totalIn: Long = 0  // real input samples fed so far (excludes flush padding)
    private var nextOut: Long = 0  // index of the next output sample to produce
    private var finished = false

    init {
        require(inRate > 0 && outRate > 0) { "Sample rates must be positive" }
        val g = gcd(inRate, outRate)
        up = outRate / g
        down = inRate / g
        require(up <= 8192) { "Unsupported sample-rate pair: $inRate -> $outRate" }

        // Cutoff in cycles per input sample: Nyquist of whichever side is lower.
        val fc = 0.5 * minOf(1.0, up.toDouble() / down.toDouble())
        kernel = FloatArray(up * taps)
        for (p in 0 until up) {
            val frac = p.toDouble() / up
            var sum = 0.0
            for (j in 0 until taps) {
                val m = j - (halfWidth - 1) // tap offset from floor(position)
                val u = frac - m            // distance from the output position, in input samples
                val v = 2.0 * fc * u
                val sinc = if (abs(v) < 1e-12) 1.0 else sin(PI * v) / (PI * v)
                val window = if (abs(u) < halfWidth) {
                    0.42 + 0.5 * cos(PI * u / halfWidth) + 0.08 * cos(2.0 * PI * u / halfWidth)
                } else {
                    0.0
                }
                val h = 2.0 * fc * sinc * window
                kernel[p * taps + j] = h.toFloat()
                sum += h
            }
            val norm = (1.0 / sum).toFloat()
            for (j in 0 until taps) kernel[p * taps + j] *= norm
        }
    }

    /** Feeds input samples and returns any output produced so far. */
    fun process(input: FloatArray): FloatArray {
        check(!finished) { "Resampler was already flushed" }
        if (input.isEmpty()) return FloatArray(0)
        append(input)
        totalIn += input.size
        return drain(flushing = false)
    }

    /** Signals end of input and returns the remaining output samples (positions before end of input). */
    fun flush(): FloatArray {
        if (finished) return FloatArray(0)
        finished = true
        append(FloatArray(halfWidth)) // zero padding for the filter tail
        return drain(flushing = true)
    }

    /** Total number of output samples that will have been produced after [flush]. */
    fun totalOutputSamples(): Long = totalIn * up / down

    private fun append(input: FloatArray) {
        val merged = FloatArray(history.size + input.size)
        System.arraycopy(history, 0, merged, 0, history.size)
        System.arraycopy(input, 0, merged, history.size, input.size)
        history = merged
    }

    private fun drain(flushing: Boolean): FloatArray {
        val totalOut = totalIn * up / down
        if (nextOut >= totalOut) {
            trim()
            return FloatArray(0)
        }
        val capacity = (totalOut - nextOut).toInt()
        val out = FloatArray(capacity)
        var produced = 0
        while (nextOut < totalOut) {
            val num = nextOut * down
            val base = num / up
            if (!flushing && base + halfWidth >= inBase + history.size) break // wait for more input
            val phase = (num % up).toInt()
            var idx = (base - (halfWidth - 1) - inBase).toInt()
            var acc = 0f
            val k = phase * taps
            for (j in 0 until taps) {
                if (idx in history.indices) acc += history[idx] * kernel[k + j]
                idx++
            }
            out[produced++] = acc
            nextOut++
        }
        trim()
        return if (produced == capacity) out else out.copyOf(produced)
    }

    private fun trim() {
        // Earliest input sample the next output will need.
        val keepFrom = nextOut * down / up - (halfWidth - 1)
        if (keepFrom > inBase) {
            val drop = minOf(keepFrom - inBase, history.size.toLong()).toInt()
            if (drop > 0) {
                history = history.copyOfRange(drop, history.size)
                inBase += drop
            }
        }
    }

    private companion object {
        fun gcd(a: Int, b: Int): Int {
            var x = a
            var y = b
            while (y != 0) {
                val t = x % y
                x = y
                y = t
            }
            return x
        }
    }
}
