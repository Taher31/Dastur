package com.shenava.offlineasr

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.shenava.offlineasr.databinding.ActivityMainBinding
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Single-screen demo:
 *  1) live Persian dictation (streaming greedy pass, then a full-context beam pass per sentence)
 *  2) transcription of any audio file picked through the system file picker
 *
 * All work runs on one background "engine" thread, so the sherpa-onnx recognizers are only ever
 * touched from that thread. Everything is on-device; the app has no INTERNET permission.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var engine: ExecutorService

    // Recognizers are created, used and released serially on the engine thread.
    @Volatile private var onlineRecognizer: OnlineRecognizer? = null
    @Volatile private var offlineRecognizer: OfflineRecognizer? = null
    @Volatile private var modelsReady = false
    @Volatile private var closing = false
    private val lite = BuildConfig.FLAVOR == "lite"
    private val pack by lazy { OfflinePack(applicationContext) }

    // Live recording state
    @Volatile private var isRecording = false
    @Volatile private var liveBusy = false // recording or decoding the last sentence
    @Volatile private var audioRecord: AudioRecord? = null
    private var liveFinalText = ""   // main thread only
    private var liveInterimText = "" // main thread only

    // File transcription state
    @Volatile private var fileBusy = false
    @Volatile private var fileText = ""

    private val micPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) startLive() else toast(getString(R.string.toast_permission_needed))
        }

    private val pickAudioLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) startFileTranscription(uri)
        }

    private val pickModel = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null && lite && !liveBusy && !fileBusy) loadModels(importUri = uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        engine = Executors.newSingleThreadExecutor { r -> Thread(r, "shenava-asr-engine") }
        binding.btnPack.setOnClickListener {
            if (!modelsReady) {
                PackDownload.choose(this, false, { pickModel.launch(arrayOf("*/*")) }) { loadModels() }
            } else {
                AlertDialog.Builder(this).setMessage(R.string.remove_pack_question)
                    .setPositiveButton(R.string.remove_pack) { _, _ -> loadModels(remove = true) }
                    .setNegativeButton(android.R.string.cancel, null).show()
            }
        }

        binding.btnRecord.setOnClickListener { onRecordClicked() }
        binding.btnLiveClear.setOnClickListener {
            if (!liveBusy) {
                liveFinalText = ""
                liveInterimText = ""
                renderLive()
            }
        }
        binding.btnLiveCopy.setOnClickListener { copyText(liveFinalText) }
        binding.btnLiveShare.setOnClickListener { shareText(liveFinalText) }

        binding.btnPickFile.setOnClickListener {
            if (modelsReady && !fileBusy && !liveBusy && !isRecording) {
                pickAudioLauncher.launch(arrayOf("audio/*"))
            }
        }
        binding.btnFileCopy.setOnClickListener { copyText(fileText) }
        binding.btnFileShare.setOnClickListener { shareText(fileText) }

        loadModels()
    }

    override fun onDestroy() {
        closing = true
        isRecording = false
        try {
            audioRecord?.stop()
        } catch (_: Exception) {
        }
        engine.execute { releaseModels() }
        engine.shutdown()
        super.onDestroy()
    }

    private fun releaseModels() {
        runCatching { onlineRecognizer?.release() }
        runCatching { offlineRecognizer?.release() }
        onlineRecognizer = null
        offlineRecognizer = null
    }

    // ---------------------------------------------------------------------------------------------
    // Model loading
    // ---------------------------------------------------------------------------------------------

    private fun loadModels(importUri: Uri? = null, remove: Boolean = false) {
        modelsReady = false
        binding.btnPack.visibility = View.GONE
        binding.tvStatus.setText(R.string.status_loading)
        updateButtons()
        val appContext = applicationContext
        engine.execute {
            try {
                releaseModels()
                if (lite) {
                    if (remove) pack.remove()
                    if (importUri != null) pack.install(importUri)
                    if (!pack.installed()) {
                        post { showPackPrompt(R.string.pack_missing) }
                        return@execute
                    }
                }
                if (closing) return@execute
                // Two threads per model: phones usually have 4 big + 4 little cores, and ONNX Runtime
                // threads on little cores only slow down the barrier.
                val threads = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(2, 4)
                Log.i(TAG, "Loading models with $threads threads")
                onlineRecognizer = Asr.createOnlineRecognizer(appContext.assets, threads)
                if (closing) return@execute
                offlineRecognizer = Asr.createOfflineRecognizer(appContext.assets, threads, if (lite) pack.files() else null)
                post {
                    modelsReady = true
                    if (lite) {
                        binding.btnPack.visibility = View.VISIBLE
                        binding.btnPack.setText(R.string.remove_pack)
                    }
                    binding.tvStatus.setText(R.string.status_ready)
                    updateButtons()
                }
            } catch (t: Throwable) {
                releaseModels()
                Log.e(TAG, "Model loading failed", t)
                val msg = t.message ?: t.javaClass.simpleName
                post {
                    if (lite) return@post showPackPrompt(R.string.pack_failed)
                    binding.tvStatus.text = getString(R.string.status_load_failed, msg)
                    updateButtons()
                }
            }
        }
    }

    private fun showPackPrompt(message: Int) {
        binding.btnPack.visibility = View.VISIBLE
        binding.btnPack.setText(R.string.import_pack)
        binding.tvStatus.setText(message)
        updateButtons()
    }

    // ---------------------------------------------------------------------------------------------
    // Live transcription (streaming pass + full-context second pass per sentence)
    // ---------------------------------------------------------------------------------------------

    private fun onRecordClicked() {
        if (isRecording) {
            stopLive()
            return
        }
        if (!modelsReady || liveBusy || fileBusy) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            startLive()
        } else {
            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    @Suppress("MissingPermission")
    private fun startLive() {
        if (!modelsReady || liveBusy || fileBusy) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val minBuf = AudioRecord.getMinBufferSize(
            Asr.SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) {
            toast(getString(R.string.error_mic))
            return
        }
        val record = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                Asr.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuf * 2, Asr.SAMPLE_RATE * 2) // at least 1 s of 16-bit mono
            )
        } catch (e: Exception) {
            Log.e(TAG, "AudioRecord init failed", e)
            null
        }
        if (record == null || record.state != AudioRecord.STATE_INITIALIZED) {
            record?.release()
            toast(getString(R.string.error_mic))
            return
        }
        try {
            record.startRecording()
        } catch (e: Exception) {
            Log.e(TAG, "startRecording failed", e)
            record.release()
            toast(getString(R.string.error_mic))
            return
        }

        audioRecord = record
        isRecording = true
        liveBusy = true
        liveInterimText = ""
        renderLive()
        binding.btnRecord.setText(R.string.btn_stop)
        binding.btnRecord.setIconResource(R.drawable.ic_stop)
        binding.tvStatus.setText(R.string.status_listening)
        updateButtons()

        val initialFinal = liveFinalText
        engine.execute { liveLoop(record, initialFinal) }
    }

    private fun stopLive() {
        if (!isRecording) return
        isRecording = false
        binding.tvStatus.setText(R.string.status_stopping)
        updateButtons()
        try {
            audioRecord?.stop()
        } catch (_: Exception) {
        }
    }

    private fun liveLoop(record: AudioRecord, initialFinal: String) {
        val online = onlineRecognizer
        val offline = offlineRecognizer
        if (online == null || offline == null) {
            releaseRecord(record)
            post {
                isRecording = false
                liveBusy = false
                audioRecord = null
                updateButtons()
            }
            return
        }

        val stream = online.createStream()
        val segment = ArrayList<FloatArray>()
        val buffer = ShortArray(1600) // 100 ms at 16 kHz
        var finalText = initialFinal

        try {
            while (isRecording && !Thread.currentThread().isInterrupted) {
                val n = record.read(buffer, 0, buffer.size)
                if (n <= 0) {
                    if (n < 0) break
                    continue
                }
                val samples = FloatArray(n) { buffer[it] * (1f / 32768f) }
                segment.add(samples)

                stream.acceptWaveform(samples, Asr.SAMPLE_RATE)
                while (online.isReady(stream)) online.decode(stream)
                val text = online.getResult(stream).text.trim()

                if (online.isEndpoint(stream)) {
                    // Sentence finished: re-decode it with the full-context encoder + beam search.
                    if (text.isNotEmpty()) {
                        val audio = OfflineTranscriber.concat(segment)
                        var refined = Asr.transcribe(offline, audio)
                        if (refined.isEmpty()) refined = text
                        finalText = appendText(finalText, refined)
                    }
                    segment.clear()
                    online.reset(stream)
                    postLive(finalText, "")
                } else {
                    postLive(finalText, text)
                }
            }

            if (closing) return
            // Stopped by the user: flush the unfinished sentence.
            stream.inputFinished()
            while (online.isReady(stream)) online.decode(stream)
            val tailText = online.getResult(stream).text.trim()
            if (segment.isNotEmpty()) {
                val audio = OfflineTranscriber.concat(segment)
                var text = if (audio.size >= Asr.SAMPLE_RATE / 5) Asr.transcribe(offline, audio) else ""
                if (text.isEmpty()) text = tailText
                finalText = appendText(finalText, text)
            }
            postLive(finalText, "", finished = true)
        } catch (t: Throwable) {
            Log.e(TAG, "Live transcription failed", t)
            post {
                binding.tvStatus.text =
                    getString(R.string.status_load_failed, t.message ?: t.javaClass.simpleName)
                binding.btnRecord.setText(R.string.btn_start)
                binding.btnRecord.setIconResource(R.drawable.ic_mic)
                isRecording = false
                liveBusy = false
                audioRecord = null
                updateButtons()
            }
        } finally {
            try {
                stream.release()
            } catch (_: Exception) {
            }
            releaseRecord(record)
        }
    }

    private fun postLive(finalText: String, interim: String, finished: Boolean = false) {
        post {
            liveFinalText = finalText
            liveInterimText = interim
            renderLive()
            if (finished) {
                isRecording = false
                liveBusy = false
                audioRecord = null
                binding.btnRecord.setText(R.string.btn_start)
                binding.btnRecord.setIconResource(R.drawable.ic_mic)
                binding.tvStatus.setText(R.string.status_ready)
                updateButtons()
            }
        }
    }

    private fun renderLive() {
        binding.tvLiveFinal.text = liveFinalText
        binding.tvLiveInterim.text = liveInterimText
    }

    private fun releaseRecord(record: AudioRecord) {
        try {
            record.stop()
        } catch (_: Exception) {
        }
        try {
            record.release()
        } catch (_: Exception) {
        }
    }

    // ---------------------------------------------------------------------------------------------
    // File transcription
    // ---------------------------------------------------------------------------------------------

    private fun startFileTranscription(uri: Uri) {
        if (!modelsReady || fileBusy || liveBusy || isRecording) return
        fileBusy = true
        fileText = ""
        binding.tvFileResult.text = ""
        binding.tvFileStatus.visibility = View.VISIBLE
        binding.tvFileStatus.setText(R.string.file_decoding)
        updateButtons()

        val appContext = applicationContext
        engine.execute {
            try {
                val samples = AudioDecoder.decodeToPcm16k(appContext, uri)
                if (closing) return@execute
                val seconds = samples.size / Asr.SAMPLE_RATE
                post { binding.tvFileStatus.text = getString(R.string.file_transcribing, 0) }
                val recognizer = offlineRecognizer
                    ?: throw IllegalStateException("model is not loaded")
                val text = OfflineTranscriber.transcribeLong(recognizer, samples) { progress ->
                    if (closing) throw java.util.concurrent.CancellationException()
                    val pct = (progress * 100).toInt().coerceIn(0, 100)
                    post { binding.tvFileStatus.text = getString(R.string.file_transcribing, pct) }
                }
                val result = if (text.isBlank()) getString(R.string.file_no_speech) else text
                post {
                    fileText = result
                    fileBusy = false
                    renderFile()
                    binding.tvFileStatus.text = getString(R.string.file_done, formatDuration(seconds))
                    updateButtons()
                }
            } catch (_: java.util.concurrent.CancellationException) {
                return@execute
            } catch (e: AudioTooLongException) {
                post {
                    fileBusy = false
                    binding.tvFileStatus.visibility = View.GONE
                    binding.tvFileResult.text = ""
                    toast(getString(R.string.file_too_long, AudioDecoder.MAX_SECONDS / 60))
                    updateButtons()
                }
            } catch (t: Throwable) {
                Log.e(TAG, "File transcription failed", t)
                post {
                    fileBusy = false
                    binding.tvFileStatus.visibility = View.GONE
                    binding.tvFileResult.text = getString(
                        R.string.file_decoding_failed, t.message ?: t.javaClass.simpleName
                    )
                    updateButtons()
                }
            }
        }
    }

    private fun renderFile() {
        binding.tvFileResult.text = fileText
    }

    private fun formatDuration(seconds: Int): String {
        val m = seconds / 60
        val s = seconds % 60
        return if (m > 0) String.format(Locale.US, "%d:%02d", m, s) else "$s ثانیه"
    }

    // ---------------------------------------------------------------------------------------------
    // Small helpers
    // ---------------------------------------------------------------------------------------------

    private fun updateButtons() {
        val ready = modelsReady
        val liveActive = isRecording || liveBusy
        binding.btnRecord.isEnabled = ready && !fileBusy && (isRecording || !liveBusy)
        binding.btnPickFile.isEnabled = ready && !fileBusy && !liveActive
        binding.btnPack.isEnabled = !fileBusy && !liveActive
        binding.btnLiveClear.isEnabled = !liveBusy
    }

    private fun appendText(base: String, extra: String): String = when {
        extra.isEmpty() -> base
        base.isEmpty() -> extra
        else -> "$base $extra"
    }

    private fun post(block: () -> Unit) {
        runOnUiThread {
            if (!isDestroyed) block()
        }
    }

    private fun copyText(text: String) {
        val t = text.trim()
        if (t.isEmpty()) {
            toast(getString(R.string.toast_nothing_to_copy))
            return
        }
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(getString(R.string.app_name), t))
        // Android 13+ shows its own clipboard confirmation.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) toast(getString(R.string.toast_copied))
    }

    private fun shareText(text: String) {
        val t = text.trim()
        if (t.isEmpty()) {
            toast(getString(R.string.toast_nothing_to_copy))
            return
        }
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, t)
        }
        startActivity(Intent.createChooser(intent, getString(R.string.share_chooser_title)))
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private companion object {
        const val TAG = "ShenavaAsr"
    }
}
