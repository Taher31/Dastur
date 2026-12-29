package com.shenava.offlineasr

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

class StreamingResamplerTest {

    private fun sine(rate: Int, freq: Double, seconds: Double, amp: Double = 0.5): FloatArray {
        val n = (rate * seconds).toInt()
        return FloatArray(n) { (amp * sin(2.0 * PI * freq * it / rate)).toFloat() }
    }

    /** Feeds [input] in chunks following [pattern] (cycling), then flushes. */
    private fun run(
        resampler: StreamingResampler,
        input: FloatArray,
        pattern: IntArray = intArrayOf(input.size),
    ): FloatArray {
        val out = ArrayList<Float>()
        var pos = 0
        var k = 0
        while (pos < input.size) {
            val len = minOf(pattern[k % pattern.size], input.size - pos)
            out.addAll(resampler.process(input.copyOfRange(pos, pos + len)).toList())
            pos += len
            k++
        }
        out.addAll(resampler.flush().toList())
        return out.toFloatArray()
    }

    private fun rms(x: FloatArray, from: Int, to: Int): Double {
        var sum = 0.0
        for (i in from until to) sum += x[i].toDouble() * x[i]
        return sqrt(sum / (to - from))
    }

    /** Estimates the frequency from positive-going zero crossings. */
    private fun zeroCrossingFreq(x: FloatArray, from: Int, to: Int, rate: Int): Double {
        var crossings = 0
        for (i in from + 1 until to) {
            if (x[i - 1] <= 0f && x[i] > 0f) crossings++
        }
        val seconds = (to - from).toDouble() / rate
        return crossings / seconds
    }

    @Test
    fun `48k to 16k keeps length, frequency and level`() {
        val input = sine(48000, 440.0, 1.0)
        val r = StreamingResampler(48000)
        val out = run(r, input)

        assertEquals(16000, out.size)
        assertEquals(16000L, r.totalOutputSamples())
        assertEquals(0.35355, rms(out, 1000, 15000), 0.02)
        assertEquals(440.0, zeroCrossingFreq(out, 1000, 15000, 16000), 8.0)
    }

    @Test
    fun `output is identical regardless of chunking`() {
        val input = sine(48000, 330.0, 0.5)
        val whole = run(StreamingResampler(48000), input)
        val chunked = run(StreamingResampler(48000), input, intArrayOf(1024, 777, 33, 4096, 1, 5000))
        assertArrayEquals(whole, chunked, 0f)
    }

    @Test
    fun `44_1k to 16k works`() {
        val input = sine(44100, 1000.0, 1.0)
        val r = StreamingResampler(44100)
        val out = run(r, input, intArrayOf(4096, 2048))

        assertEquals(16000, out.size)
        assertEquals(0.35355, rms(out, 1000, 14500), 0.02)
        assertEquals(1000.0, zeroCrossingFreq(out, 1000, 14500, 16000), 12.0)
    }

    @Test
    fun `upsampling 8k to 16k works`() {
        val input = sine(8000, 300.0, 0.5)
        val out = run(StreamingResampler(8000), input, intArrayOf(160, 320))

        assertEquals(8000, out.size)
        assertEquals(0.35355, rms(out, 500, 7000), 0.02)
        assertEquals(300.0, zeroCrossingFreq(out, 500, 7000, 16000), 6.0)
    }

    @Test
    fun `other common rates produce the right number of samples`() {
        for ((inRate, outRate) in listOf(32000 to 16000, 24000 to 16000, 22050 to 16000, 11025 to 16000, 16000 to 16000)) {
            val input = sine(inRate, 500.0, 1.0)
            val out = run(StreamingResampler(inRate, outRate), input, intArrayOf(1024, 333))
            assertEquals("rate $inRate", 16000, out.size)
            assertEquals("rate $inRate", 500.0, zeroCrossingFreq(out, 500, 14000, 16000), 10.0)
        }
    }

    @Test
    fun `content above the 8 kHz output Nyquist is filtered out`() {
        for (freq in listOf(12000.0, 16000.0, 20000.0)) {
            val input = sine(48000, freq, 1.0)
            val out = run(StreamingResampler(48000), input)
            val level = rms(out, 500, 14000)
            assertTrue("alias of $freq Hz leaks: rms=$level", level < 0.02)
        }
    }

    @Test
    fun `dc passes through unchanged`() {
        val input = FloatArray(44100) { 0.3f }
        val out = run(StreamingResampler(44100), input)
        assertEquals(16000, out.size)
        for (i in 500 until 15000) assertEquals(0.3f, out[i], 1e-3f)
        assertTrue(abs(rms(out, 500, 15000) - 0.3) < 1e-3)
    }
}
