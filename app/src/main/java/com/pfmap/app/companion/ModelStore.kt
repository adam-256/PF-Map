package com.pfmap.app.companion

import android.app.ActivityManager
import android.content.Context
import android.net.Uri
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL

/** An on-device model the companion can run. */
data class ModelOption(
    val id: String,
    val title: String,
    val blurb: String,
    /** Hugging Face repo and file of the LiteRT-LM build. */
    val repo: String,
    val file: String,
    /** Phones with less RAM than this get the lighter option recommended. */
    val minRamGb: Int,
    val contextTokens: Int,
) {
    val url: String get() = "https://huggingface.co/$repo/resolve/main/$file"
    val page: String get() = "https://huggingface.co/$repo"
}

object ModelCatalog {
    /** Google's Gemma 4 E4B in LiteRT-LM format: the strongest open model that runs well on a Pixel 10, with native tool calling. */
    val GEMMA4_E4B = ModelOption(
        "gemma-4-e4b", "Gemma 4 E4B",
        "Google's strongest open model for phones. Best on a Pixel 10. A few GB.",
        "litert-community/gemma-4-E4B-it-litert-lm", "gemma-4-E4B-it.litertlm", minRamGb = 10, contextTokens = 32_768,
    )
    val GEMMA4_E2B = ModelOption(
        "gemma-4-e2b", "Gemma 4 E2B",
        "Lighter and faster, a bit less capable. For phones with less memory.",
        "litert-community/gemma-4-E2B-it-litert-lm", "gemma-4-E2B-it.litertlm", minRamGb = 6, contextTokens = 16_384,
    )
    val ALL = listOf(GEMMA4_E4B, GEMMA4_E2B)

    fun byId(id: String?) = ALL.firstOrNull { it.id == id }

    fun totalRamGb(ctx: Context): Double {
        val mi = ActivityManager.MemoryInfo()
        (ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(mi)
        return mi.totalMem / 1e9
    }

    fun recommended(ctx: Context): ModelOption = if (totalRamGb(ctx) >= GEMMA4_E4B.minRamGb - 0.5) GEMMA4_E4B else GEMMA4_E2B
}

class NeedsTokenException : IOException("This model needs a Hugging Face access token")

/** Model files on the phone: download (resumable), import from storage, and lookup. */
class ModelStore(private val ctx: Context) {
    val dir = File(ctx.filesDir, "models").apply { mkdirs() }

    fun file(o: ModelOption) = File(dir, o.file)
    private fun part(o: ModelOption) = File(dir, o.file + ".part")

    fun installed(o: ModelOption): Boolean = file(o).isFile && file(o).length() > 50_000_000L

    fun partialBytes(o: ModelOption): Long = part(o).takeIf { it.isFile }?.length() ?: 0L

    fun delete(o: ModelOption) { file(o).delete(); part(o).delete() }

    /**
     * Downloads [o], resuming a partial file. Hugging Face redirects to a CDN; the token (if any) is sent
     * only to huggingface.co. Throws [NeedsTokenException] on 401/403 (a gated model).
     */
    fun download(o: ModelOption, token: String?, onProgress: (Long, Long) -> Unit, cancelled: () -> Boolean) {
        val tmp = part(o)
        var target = o.url
        var have = tmp.takeIf { it.isFile }?.length() ?: 0L
        repeat(6) {
            val conn = (URL(target).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 20_000
                readTimeout = 60_000
                setRequestProperty("User-Agent", "CloudWandering-Android")
                if (have > 0) setRequestProperty("Range", "bytes=$have-")
                if (!token.isNullOrBlank() && url.host.endsWith("huggingface.co")) setRequestProperty("Authorization", "Bearer ${token.trim()}")
            }
            try {
                val code = conn.responseCode
                if (code in 300..399) {
                    target = URL(URL(target), conn.getHeaderField("Location") ?: throw IOException("Redirect without a location")).toString()
                    return@repeat
                }
                if (code == 401 || code == 403) throw NeedsTokenException()
                if (code == 416) { // already complete
                    tmp.renameTo(file(o)); return
                }
                if (code !in 200..299) throw IOException("Download failed: HTTP $code")
                if (code == 200) have = 0 // server ignored the range
                val total = when (code) {
                    206 -> conn.getHeaderField("Content-Range")?.substringAfter('/')?.toLongOrNull() ?: -1L
                    else -> conn.contentLengthLong
                }
                RandomAccessFile(tmp, "rw").use { out ->
                    out.setLength(have); out.seek(have)
                    conn.inputStream.use { input ->
                        val buf = ByteArray(1 shl 16)
                        var done = have
                        var lastReport = 0L
                        while (true) {
                            if (cancelled()) throw IOException("Cancelled")
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            done += n
                            if (done - lastReport > 4_000_000) { onProgress(done, total); lastReport = done }
                        }
                        onProgress(done, total)
                        if (total > 0 && done < total) throw IOException("Download stopped early; it will resume")
                    }
                }
                if (!tmp.renameTo(file(o))) throw IOException("Couldn't save the model")
                return
            } finally {
                conn.disconnect()
            }
        }
        throw IOException("Too many redirects")
    }

    /** Copies a .litertlm file the person already has (Files app, USB) into the app. */
    fun importFrom(uri: Uri, o: ModelOption, onProgress: (Long) -> Unit) {
        val tmp = part(o)
        ctx.contentResolver.openInputStream(uri)?.use { input ->
            tmp.outputStream().use { out ->
                val buf = ByteArray(1 shl 16)
                var done = 0L
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    done += n
                    if (done % (64L shl 20) < buf.size) onProgress(done)
                }
            }
        } ?: throw IOException("Couldn't open that file")
        if (!tmp.renameTo(file(o))) throw IOException("Couldn't save the model")
    }
}
