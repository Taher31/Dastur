package com.shenava.offlineasr

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import java.nio.ByteBuffer
import java.nio.ByteOrder

open class AudioDecodeException(message: String) : Exception(message)

class AudioTooLongException : AudioDecodeException("audio is too long")

/**
 * Decodes any Android-supported audio file into mono 16 kHz float PCM in [-1, 1].
 *
 * Pipeline: MediaExtractor -> MediaCodec -> downmix to mono -> band-limited resample to 16 kHz.
 * Memory stays flat for long files because resampling happens chunk by chunk.
 */
object AudioDecoder {
    const val TARGET_SAMPLE_RATE = 16000
    const val MAX_SECONDS = 20 * 60

    @Throws(AudioDecodeException::class)
    fun decodeToPcm16k(context: Context, uri: Uri, maxSeconds: Int = MAX_SECONDS): FloatArray {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            try {
                extractor.setDataSource(context, uri, null)
            } catch (e: Exception) {
                throw AudioDecodeException(e.message ?: "cannot open audio file")
            }

            var trackIndex = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    trackIndex = i
                    format = f
                    break
                }
            }
            if (trackIndex < 0 || format == null) throw AudioDecodeException("no audio track found")
            extractor.selectTrack(trackIndex)

            val mime = format.getString(MediaFormat.KEY_MIME)!!
            var outRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var outChannels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            var pcmEncoding = pcmEncodingOf(format)

            codec = try {
                MediaCodec.createDecoderByType(mime)
            } catch (e: Exception) {
                throw AudioDecodeException("no decoder for $mime")
            }
            codec.configure(format, null, null, 0)
            codec.start()

            var resampler = StreamingResampler(outRate, TARGET_SAMPLE_RATE)
            val chunks = ArrayList<FloatArray>()
            var totalOut = 0L
            val maxOut = maxSeconds.toLong() * TARGET_SAMPLE_RATE

            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false

            while (!outputDone) {
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val inputBuf = codec.getInputBuffer(inIdx)
                        val size = if (inputBuf != null) extractor.readSampleData(inputBuf, 0) else -1
                        if (size < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(inIdx, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }

                when (val outIdx = codec.dequeueOutputBuffer(info, 10_000)) {
                    MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val f = codec.outputFormat
                        val newRate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        val newChannels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        val newEncoding = pcmEncodingOf(f)
                        outChannels = newChannels
                        pcmEncoding = newEncoding
                        if (newRate != outRate) {
                            val tail = resampler.flush()
                            if (tail.isNotEmpty()) {
                                chunks.add(tail)
                                totalOut += tail.size
                            }
                            outRate = newRate
                            resampler = StreamingResampler(outRate, TARGET_SAMPLE_RATE)
                        }
                    }

                    MediaCodec.INFO_TRY_AGAIN_LATER -> Unit

                    else -> if (outIdx >= 0) {
                        try {
                            if (info.size > 0) {
                                val outBuf = codec.getOutputBuffer(outIdx)
                                if (outBuf != null) {
                                    outBuf.position(info.offset)
                                    outBuf.limit(info.offset + info.size)
                                    val mono = downmix(outBuf, pcmEncoding, outChannels)
                                    val pcm = resampler.process(mono)
                                    if (pcm.isNotEmpty()) {
                                        chunks.add(pcm)
                                        totalOut += pcm.size
                                    }
                                }
                            }
                            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                                outputDone = true
                                val tail = resampler.flush()
                                if (tail.isNotEmpty()) {
                                    chunks.add(tail)
                                    totalOut += tail.size
                                }
                            }
                        } finally {
                            codec.releaseOutputBuffer(outIdx, false)
                        }
                        if (totalOut > maxOut) throw AudioTooLongException()
                    }
                }
            }

            if (totalOut <= 0L) throw AudioDecodeException("empty audio")
            val result = FloatArray(totalOut.toInt())
            var pos = 0
            for (c in chunks) {
                System.arraycopy(c, 0, result, pos, c.size)
                pos += c.size
            }
            return result
        } catch (e: AudioDecodeException) {
            throw e
        } catch (e: Exception) {
            throw AudioDecodeException(e.message ?: e.javaClass.simpleName)
        } finally {
            try {
                codec?.stop()
            } catch (_: Exception) {
            }
            try {
                codec?.release()
            } catch (_: Exception) {
            }
            try {
                extractor.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun pcmEncodingOf(format: MediaFormat): Int =
        if (format.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
            format.getInteger(MediaFormat.KEY_PCM_ENCODING)
        } else {
            AudioFormat.ENCODING_PCM_16BIT
        }

    /** Converts an interleaved PCM buffer with [channels] channels into mono floats (averaged). */
    private fun downmix(buf: ByteBuffer, encoding: Int, channels: Int): FloatArray {
        buf.order(ByteOrder.nativeOrder())
        val bytesPerSample = when (encoding) {
            AudioFormat.ENCODING_PCM_FLOAT -> 4
            AudioFormat.ENCODING_PCM_8BIT -> 1
            else -> 2
        }
        val frameBytes = bytesPerSample * channels
        if (frameBytes <= 0) return FloatArray(0)
        val frames = buf.remaining() / frameBytes
        val out = FloatArray(frames)
        val inv = 1f / channels
        for (i in 0 until frames) {
            var sum = 0f
            for (c in 0 until channels) {
                sum += when (encoding) {
                    AudioFormat.ENCODING_PCM_FLOAT -> buf.float
                    AudioFormat.ENCODING_PCM_8BIT -> ((buf.get().toInt() and 0xFF) - 128) / 128f
                    else -> buf.short / 32768f
                }
            }
            out[i] = sum * inv
        }
        return out
    }
}
