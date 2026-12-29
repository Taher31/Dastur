package com.shenava.offlineasr

import android.content.res.AssetManager
import com.k2fsa.sherpa.onnx.EndpointConfig
import com.k2fsa.sherpa.onnx.EndpointRule
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import java.io.File

/**
 * Shenava Rizeh v1.5 (Persian + English, 60M Zipformer2 RNN-T, int4/int8) running on sherpa-onnx.
 *
 * Model files are bundled in app/src/main/assets/shenava/:
 *   encoder.int4.onnx          full-context encoder (offline / second pass)
 *   streaming/encoder.int4.onnx cache-aware streaming encoder (live captions)
 *   decoder.int8.onnx, joiner.int8.onnx, tokens.txt
 */
object Asr {
    const val SAMPLE_RATE = 16000

    private const val DIR = "shenava"
    private const val ENCODER_OFFLINE = "$DIR/encoder.int4.onnx"
    private const val ENCODER_ONLINE = "$DIR/streaming/encoder.int4.onnx"
    private const val DECODER = "$DIR/decoder.int8.onnx"
    private const val JOINER = "$DIR/joiner.int8.onnx"
    private const val TOKENS = "$DIR/tokens.txt"

    /** Streaming (cache-aware) recognizer for live transcription. */
    fun createOnlineRecognizer(assets: AssetManager, numThreads: Int): OnlineRecognizer {
        val config = OnlineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80),
            modelConfig = OnlineModelConfig(
                transducer = OnlineTransducerModelConfig(
                    encoder = ENCODER_ONLINE,
                    decoder = DECODER,
                    joiner = JOINER,
                ),
                tokens = TOKENS,
                numThreads = numThreads,
                provider = "cpu",
                modelType = "zipformer2",
            ),
            endpointConfig = EndpointConfig(
                // Finish the sentence after 2.4 s of silence, after 1.4 s once speech was heard,
                // or force a cut at 20 s.
                rule1 = EndpointRule(mustContainNonSilence = false, minTrailingSilence = 2.4f, minUtteranceLength = 0.0f),
                rule2 = EndpointRule(mustContainNonSilence = true, minTrailingSilence = 1.4f, minUtteranceLength = 0.0f),
                rule3 = EndpointRule(mustContainNonSilence = false, minTrailingSilence = 0.0f, minUtteranceLength = 20.0f),
            ),
            enableEndpoint = true,
            decodingMethod = "greedy_search",
        )
        return OnlineRecognizer(assetManager = assets, config = config)
    }

    /** Full-context recognizer with beam search, used for the final pass and for files. */
    fun createOfflineRecognizer(assets: AssetManager, numThreads: Int, privateDir: File? = null): OfflineRecognizer {
        // sherpa selects either newFromFile or newFromAsset for the entire model.
        fun path(asset: String) = privateDir?.let { File(it, asset.substringAfterLast('/')).absolutePath } ?: asset
        val config = OfflineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80),
            modelConfig = OfflineModelConfig(
                transducer = OfflineTransducerModelConfig(
                    encoder = path(ENCODER_OFFLINE),
                    decoder = path(DECODER),
                    joiner = path(JOINER),
                ),
                tokens = path(TOKENS),
                numThreads = numThreads,
                provider = "cpu",
            ),
            decodingMethod = "modified_beam_search",
            maxActivePaths = 4,
        )
        return OfflineRecognizer(assetManager = if (privateDir == null) assets else null, config = config)
    }

    /** One full-context pass over a mono 16 kHz clip. */
    fun transcribe(recognizer: OfflineRecognizer, samples: FloatArray): String {
        if (samples.isEmpty()) return ""
        val stream = recognizer.createStream()
        return try {
            stream.acceptWaveform(samples, SAMPLE_RATE)
            recognizer.decode(stream)
            recognizer.getResult(stream).text.trim()
        } finally {
            stream.release()
        }
    }
}

/** Helpers for transcribing long recordings with the offline recognizer. */
object OfflineTranscriber {
    private const val FRAME = 320 // 20 ms at 16 kHz

    /**
     * Transcribes audio of any length. Long audio is cut at the quietest 20 ms frame near each
     * chunk boundary, so chunks never split a word in the middle of speech.
     */
    fun transcribeLong(
        recognizer: OfflineRecognizer,
        samples: FloatArray,
        maxChunkSeconds: Int = 25,
        onProgress: (Float) -> Unit = {},
    ): String {
        val chunks = splitAtSilence(samples, maxChunkSeconds * Asr.SAMPLE_RATE, 3 * Asr.SAMPLE_RATE)
        val sb = StringBuilder()
        chunks.forEachIndexed { index, chunk ->
            val text = Asr.transcribe(recognizer, chunk)
            if (text.isNotEmpty()) {
                if (sb.isNotEmpty()) sb.append(' ')
                sb.append(text)
            }
            onProgress((index + 1f) / chunks.size)
        }
        return sb.toString()
    }

    /**
     * Splits [samples] into pieces no longer than [maxLen], cutting at the quietest 20 ms frame
     * inside the last [searchLen] samples before each boundary.
     */
    fun splitAtSilence(samples: FloatArray, maxLen: Int, searchLen: Int): List<FloatArray> {
        require(maxLen > FRAME) { "maxLen too small" }
        if (samples.size <= maxLen) return listOf(samples)
        val out = ArrayList<FloatArray>()
        var start = 0
        while (samples.size - start > maxLen) {
            val limit = start + maxLen
            val from = maxOf(start + maxLen / 2, limit - searchLen)
            var bestPos = limit
            var bestEnergy = Float.MAX_VALUE
            var p = from
            while (p + FRAME <= limit) {
                var energy = 0f
                for (k in p until p + FRAME) energy += samples[k] * samples[k]
                if (energy < bestEnergy) {
                    bestEnergy = energy
                    bestPos = p + FRAME / 2
                }
                p += FRAME
            }
            out.add(samples.copyOfRange(start, bestPos))
            start = bestPos
        }
        out.add(samples.copyOfRange(start, samples.size))
        return out
    }

    /** Concatenates float chunks into one array. */
    fun concat(chunks: List<FloatArray>): FloatArray {
        var total = 0
        for (c in chunks) total += c.size
        val out = FloatArray(total)
        var pos = 0
        for (c in chunks) {
            System.arraycopy(c, 0, out, pos, c.size)
            pos += c.size
        }
        return out
    }
}
