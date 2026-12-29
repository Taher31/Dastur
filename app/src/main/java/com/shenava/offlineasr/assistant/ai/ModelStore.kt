package com.shenava.offlineasr.assistant.ai

import android.content.Context
import android.net.Uri
import com.shenava.offlineasr.BuildConfig
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.security.MessageDigest

class ModelException(message: String) : Exception(message)

/**
 * Private storage for the optional local text model (Qwen3-0.6B Q4_K_M, 396,705,472 bytes).
 *
 * The file is copied to app-private storage with progress, hashed, then moved atomically; a
 * matching `.ok` marker records the verified hash so later runs never copy or hash 397 MB again.
 */
class ModelStore(private val context: Context) {
    val dir = File(context.noBackupFilesDir, MODEL_DIR)
    val file = File(dir, MODEL_FILE)
    private val marker = File(dir, "$MODEL_FILE.ok")

    /** True when the verified copy is ready to load. Cheap: no hashing on the hot path. */
    fun installed(): Boolean = file.isFile && file.length() == MODEL_BYTES && marker.isFile

    /** True for the AI edition whose APK carries the model as an uncompressed asset. */
    fun bundled(): Boolean = BuildConfig.BUNDLED_AI && assetSize() == MODEL_BYTES

    private fun assetSize(): Long = runCatching {
        context.assets.openFd(ASSET).use { it.length }
    }.getOrDefault(-1L)

    fun freeBytes(): Long {
        dir.mkdirs()
        return dir.usableSpace
    }

    /** Short identifier for status screens. */
    fun describe(): String = when {
        installed() -> "آماده • Qwen3-0.6B • Q4_K_M • ۳۹۷ مگابایت"
        bundled() -> "مدل داخل بسته AI است و در اولین استفاده آماده می‌شود"
        else -> "نصب نشده • فایل Qwen3-0.6B-Q4_K_M.gguf (۳۹۷ مگابایت) لازم است"
    }

    /**
     * Copies the bundled asset out of the APK on first use. Returns the existing file when it is
     * already verified, so repeated AI requests never copy again.
     */
    fun ensureBundled(onProgress: (Int) -> Unit = {}) {
        if (installed()) return
        if (!BuildConfig.BUNDLED_AI) throw ModelException("این نسخه مدل داخلی ندارد.")
        if (assetSize() != MODEL_BYTES) throw ModelException("مدل داخل بسته ناقص یا نامعتبر است.")
        dir.mkdirs()
        val tmp = File.createTempFile("bundled-", ".tmp", dir)
        try {
            context.assets.open(ASSET).use { input -> copyHashed(input, tmp, MODEL_BYTES, onProgress) }
            tmp.renameTo(file)
            verifyAndMark(file, marker)
            if (!installed()) throw ModelException("ذخیره مدل کامل نشد.")
        } finally {
            tmp.delete()
        }
    }

    /** Imports a user-picked GGUF file. Only the pinned model is accepted. */
    fun import(uri: Uri, onProgress: (Int) -> Unit = {}) {
        if (freeBytes() < MODEL_BYTES + 64L * 1024 * 1024) {
            throw ModelException("فضای خالی کافی نیست. حدود ۴۶۰ مگابایت آزاد لازم است.")
        }
        dir.mkdirs()
        val stream: InputStream = context.contentResolver.openInputStream(uri)
            ?: throw ModelException("فایل انتخاب‌شده خوانده نشد.")
        val tmp = File.createTempFile("import-", ".tmp", dir)
        try {
            stream.use { input -> copyHashed(input, tmp, MODEL_BYTES, onProgress) }
            if (!tmp.renameTo(file)) throw ModelException("ذخیره فایل مدل ممکن نشد.")
            verifyAndMark(file, marker)
            if (!installed()) throw ModelException("اعتبارسنجی مدل ناموفق بود.")
        } finally {
            tmp.delete()
        }
    }

    fun remove() {
        marker.delete()
        file.delete()
    }

    private fun copyHashed(input: InputStream, target: File, limit: Long, onProgress: (Int) -> Unit) {
        val digest = MessageDigest.getInstance("SHA-256")
        var total = 0L
        var lastPercent = -1
        FileOutputStream(target).use { output ->
            val buffer = ByteArray(1 shl 20)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                total += n
                if (total > limit) throw ModelException("فایل بزرگ‌تر از مدل Qwen3-0.6B Q4_K_M است؛ فایل دیگری انتخاب کن.")
                digest.update(buffer, 0, n)
                output.write(buffer, 0, n)
                val percent = (total * 100 / limit).toInt()
                if (percent != lastPercent) {
                    lastPercent = percent
                    onProgress(percent)
                }
            }
            output.fd.sync()
        }
        if (total != MODEL_BYTES) {
            throw ModelException("فایل ناقص است ($total بایت از $MODEL_BYTES بایت).")
        }
        val sha = digest.digest().joinToString("") { "%02x".format(it) }
        if (sha != MODEL_SHA256) throw ModelException("هش مدل با نسخه Qwen3-0.6B Q4_K_M نمی‌خواند.")
    }

    private fun verifyAndMark(target: File, stamp: File) {
        if (target.length() != MODEL_BYTES) return
        val digest = MessageDigest.getInstance("SHA-256")
        target.inputStream().use { input ->
            val buffer = ByteArray(1 shl 20)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        val sha = digest.digest().joinToString("") { "%02x".format(it) }
        if (sha == MODEL_SHA256) stamp.writeText("$sha $MODEL_BYTES\n")
    }

    companion object {
        const val MODEL_NAME = "Qwen3-0.6B"
        const val MODEL_QUANT = "Q4_K_M"
        const val MODEL_FILE = "Qwen3-0.6B-Q4_K_M.gguf"
        const val MODEL_BYTES = 396_705_472L
        const val MODEL_SHA256 = "ac2d97712095a558e31573f62f466a3f9d93990898b0ec79d7c974c1780d524a"
        const val MODEL_SOURCE = "https://huggingface.co/unsloth/Qwen3-0.6B-GGUF"
        const val MODEL_LICENSE = "Apache-2.0 (Qwen3-0.6B, Alibaba Cloud / Unsloth GGUF)"
        private const val MODEL_DIR = "models"
        private const val ASSET = "models/$MODEL_FILE"
    }
}
