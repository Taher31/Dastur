package com.shenava.offlineasr

import android.content.Context
import android.net.Uri
import java.io.File
import java.security.MessageDigest

/** Install only the matching Shenava v1.5 encoder. All paths are app-private and fixed. */
internal class OfflinePack(private val context: Context) {
    private val dir = File(context.noBackupFilesDir, "shenava-1.5")
    private val encoder = File(dir, "encoder.int4.onnx")

    fun installed() = encoder.isFile && encoder.length() == SIZE

    fun install(uri: Uri) {
        check(dir.isDirectory || dir.mkdirs())
        val temp = File.createTempFile("encoder-", ".tmp", dir)
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            var size = 0L
            checkNotNull(context.contentResolver.openInputStream(uri)).use { input ->
                temp.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        size += count
                        require(count > 0 && size <= SIZE)
                        digest.update(buffer, 0, count)
                        output.write(buffer, 0, count)
                    }
                    require(size == SIZE && digest.digest().joinToString("") { "%02x".format(it) } == HASH)
                    output.fd.sync()
                }
            }
            check(temp.renameTo(encoder))
        } finally {
            temp.delete()
        }
    }

    fun remove() {
        check(!dir.exists() || dir.deleteRecursively())
    }

    fun files(): File {
        check(installed())
        // File mode also needs the small shared decoder, joiner and vocabulary on disk.
        for (name in listOf("decoder.int8.onnx", "joiner.int8.onnx", "tokens.txt")) {
            val target = File(dir, name)
            if (target.isFile) continue
            val tmp = File.createTempFile("shared-", ".tmp", dir)
            try {
                context.assets.open("shenava/$name").use { input ->
                    tmp.outputStream().use { output -> input.copyTo(output) }
                }
                check(tmp.renameTo(target))
            } finally {
                tmp.delete()
            }
        }
        return dir
    }

    private companion object {
        const val SIZE = 46_478_407L
        const val HASH = "3d0a2dd7fa6b82d4e441b9fd988edaf48d8c62497055fad73898ce3dfec0c1a6"
    }
}
