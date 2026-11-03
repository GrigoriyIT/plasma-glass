package local.recorder

import android.content.Context
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Downloads a model once (over the network, then offline forever). Writes to a .part file
 * and renames on success so a half-download is never used. Handles both the Whisper STT
 * model and the Qwen LLM summary model.
 */
object ModelDownloader {
    private const val WHISPER_URL =
        "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/${Transcriber.MODEL_NAME}"
    private const val LLM_URL =
        "https://huggingface.co/Qwen/Qwen2.5-3B-Instruct-GGUF/resolve/main/${Summarizer.MODEL_NAME}"

    @Volatile var progress: Int = -1    // 0..100 while downloading, -1 idle
        private set
    @Volatile var downloading: Boolean = false
        private set

    fun downloadWhisper(context: Context, onProgress: (Int) -> Unit = {}, onDone: (Boolean) -> Unit) =
        download(WHISPER_URL, Transcriber.modelFile(context), onProgress, onDone)

    fun downloadLlm(context: Context, onProgress: (Int) -> Unit = {}, onDone: (Boolean) -> Unit) =
        download(LLM_URL, Summarizer.modelFile(context), onProgress, onDone)

    private fun download(url: String, dest: File, onProgress: (Int) -> Unit, onDone: (Boolean) -> Unit) {
        if (downloading) return
        if (dest.exists()) { onDone(true); return }
        downloading = true
        progress = 0
        Thread {
            val tmp = File(dest.parentFile, dest.name + ".part")
            val ok = runCatching {
                val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 20_000; readTimeout = 30_000; instanceFollowRedirects = true
                }
                conn.inputStream.use { input ->
                    val total = conn.contentLengthLong.takeIf { it > 0 } ?: Long.MAX_VALUE
                    tmp.outputStream().use { out ->
                        val buf = ByteArray(1 shl 16)
                        var read = 0L
                        while (true) {
                            val n = input.read(buf); if (n < 0) break
                            out.write(buf, 0, n); read += n
                            val p = if (total == Long.MAX_VALUE) 0 else (read * 100 / total).toInt().coerceIn(0, 100)
                            if (p != progress) { progress = p; onProgress(p) }
                        }
                    }
                }
                tmp.renameTo(dest)
            }.getOrDefault(false)
            if (!ok) tmp.delete()
            downloading = false
            progress = -1
            onDone(ok && dest.exists())
        }.start()
    }
}
