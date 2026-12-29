package com.shenava.offlineasr

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class OfflineTranscriberTest {

    @Test
    fun `short audio is returned as a single chunk`() {
        val samples = FloatArray(1000) { 0.1f }
        val chunks = OfflineTranscriber.splitAtSilence(samples, maxLen = 16000, searchLen = 4800)
        assertEquals(1, chunks.size)
        assertTrue(chunks[0] === samples)
    }

    @Test
    fun `long audio is split without losing samples and without exceeding maxLen`() {
        val rate = 16000
        val samples = FloatArray(rate * 10) { (0.3 * sin(2 * PI * 220.0 * it / rate)).toFloat() }
        val chunks = OfflineTranscriber.splitAtSilence(samples, maxLen = rate * 5, searchLen = rate * 2)

        assertTrue(chunks.size >= 3)
        for (c in chunks) assertTrue("chunk too long: ${c.size}", c.size <= rate * 5)
        val joined = OfflineTranscriber.concat(chunks)
        assertEquals(samples.size, joined.size)
        assertArrayEquals(samples, joined, 0f)
    }

    @Test
    fun `cut lands in the quiet region near the boundary`() {
        val rate = 16000
        val samples = FloatArray(rate * 10) { (0.5 * sin(2 * PI * 300.0 * it / rate)).toFloat() }
        // silence between 4.3 s and 4.7 s
        for (i in (rate * 4.3).toInt() until (rate * 4.7).toInt()) samples[i] = 0f

        val chunks = OfflineTranscriber.splitAtSilence(samples, maxLen = rate * 5, searchLen = rate * 2)
        val cut = chunks[0].size
        assertTrue("cut at $cut (${cut / rate.toFloat()} s) is not inside the quiet region", cut in (rate * 4.3).toInt()..(rate * 4.7).toInt())
    }
}
