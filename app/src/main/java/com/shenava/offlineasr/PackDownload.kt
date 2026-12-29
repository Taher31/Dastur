package com.shenava.offlineasr

import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.shenava.offlineasr.assistant.ai.ModelStore
import kotlinx.coroutines.*
import java.io.File
import java.net.URL
import java.security.MessageDigest
import javax.net.ssl.HttpsURLConnection

/** User-initiated resumable transfer. Only verified bytes ever enter a model directory. */
object PackDownload {
    private val lock = Any()
    fun choose(host: AppCompatActivity, ai: Boolean, pick: () -> Unit, done: () -> Unit) {
        val label = if (ai) "مدل هوش مصنوعی • ۳۹۷ مگابایت" else "دیکته دقیق و تبدیل فایل • ۴۶ مگابایت"
        AlertDialog.Builder(host).setTitle(label)
            .setMessage("دانلود با اینترنت گوشی انجام می‌شود. در صورت قطع، دوباره دانلود را بزن تا ادامه پیدا کند.")
            .setPositiveButton("دانلود") { _, _ -> download(host, ai, label, done) }
            .setNeutralButton("انتخاب فایل") { _, _ -> pick() }
            .setNegativeButton("لغو", null).show()
    }

    private fun download(host: AppCompatActivity, ai: Boolean, label: String, done: () -> Unit) {
        val dialog = AlertDialog.Builder(host).setTitle(label).setMessage("اتصال…")
            .setNegativeButton("توقف", null).setCancelable(false).show()
        val job = host.lifecycleScope.launch {
            val result = runCatching {
                val context = coroutineContext
                withContext(Dispatchers.IO) {
                    synchronized(lock) {
                        val store = ModelStore(host.applicationContext)
                        val file = if (ai) store.file else File(host.noBackupFilesDir, "shenava-1.5/encoder.int4.onnx")
                        val url = if (ai) ModelStore.MODEL_SOURCE + "/resolve/50968a4468ef4233ed78cd7c3de230dd1d61a56b/" + ModelStore.MODEL_FILE
                            else "https://raw.githubusercontent.com/Taher31/Dastur/40aec28265c3058e9234786b427baefe7c1b22f6/app/src/main/assets/shenava/encoder.int4.onnx"
                        val size = if (ai) ModelStore.MODEL_BYTES else OfflinePack.SIZE
                        val hash = if (ai) ModelStore.MODEL_SHA256 else OfflinePack.HASH
                        val temp = File(host.noBackupFilesDir, file.name + ".part")
                        if (temp.length() > size) temp.delete()
                        require(temp.parentFile!!.usableSpace > size - temp.length() + 16_000_000)
                        var last = -1
                        if (temp.length() < size) {
                            val http = URL(url).openConnection() as HttpsURLConnection
                            try {
                                http.connectTimeout = 20000
                                http.readTimeout = 30000
                                http.setRequestProperty("Accept-Encoding", "identity")
                                val offset = temp.length()
                                if (offset > 0) http.setRequestProperty("Range", "bytes=$offset-")
                                val append = http.responseCode == 206
                                if (append) require(http.getHeaderField("Content-Range")?.startsWith("bytes $offset-") == true)
                                else require(http.responseCode == 200)
                                var total = if (append) offset else 0L
                                http.inputStream.use { input ->
                                    java.io.FileOutputStream(temp, append).use { output ->
                                        val buf = ByteArray(128 * 1024)
                                        while (true) {
                                            context.ensureActive()
                                            val read = input.read(buf)
                                            if (read < 0) break
                                            total += read
                                            require(total <= size)
                                            output.write(buf, 0, read)
                                            val pct = (total * 100 / size).toInt()
                                            if (last != pct) {
                                                last = pct
                                                host.runOnUiThread { if (dialog.isShowing) dialog.setMessage(if (pct == 100) "بررسی فایل…" else "دانلود $pct٪") }
                                            }
                                        }
                                        output.fd.sync()
                                    }
                                }
                            } finally { http.disconnect() }
                        }
                        require(temp.length() == size)
                        val digest = MessageDigest.getInstance("SHA-256")
                        temp.inputStream().use { input ->
                            val buf = ByteArray(128 * 1024)
                            while (true) {
                                context.ensureActive()
                                val read = input.read(buf)
                                if (read < 0) break
                                digest.update(buf, 0, read)
                            }
                        }
                        if (digest.digest().joinToString("") { "%02x".format(it) } != hash) {
                            temp.delete()
                            error("checksum")
                        }
                        context.ensureActive()
                        file.parentFile!!.mkdirs()
                        check(temp.renameTo(file))
                        if (ai) File(file.parentFile, file.name + ".ok").writeText("$hash $size\n")
                    }
                }
            }
            dialog.dismiss()
            ensureActive()
            if (result.isSuccess) done() else AlertDialog.Builder(host)
                .setMessage("دانلود یا بررسی فایل ناموفق بود. اینترنت و فضای خالی را بررسی کن.")
                .setPositiveButton("تلاش مجدد") { _, _ -> download(host, ai, label, done) }
                .setNegativeButton("بستن", null).show()
        }
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener { job.cancel(); dialog.dismiss() }
        host.lifecycle.addObserver(object : androidx.lifecycle.DefaultLifecycleObserver {
            override fun onDestroy(owner: androidx.lifecycle.LifecycleOwner) { dialog.dismiss() }
        })
    }
}
