package local.recorder

import android.content.Context
import local.recorder.llm.LlamaNative
import java.io.File

/**
 * Offline LLM note: a short structured summary of a transcript via Qwen2.5-3B (llama.cpp).
 * Loads the model once; heavy, so callers run it off the main thread (on charge). Everything
 * stays on the device.
 */
class Summarizer(modelPath: String) {
    private val ptr = LlamaNative.loadModel(modelPath)
    private val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 6)

    fun ready(): Boolean = ptr != 0L

    fun summarize(transcript: String): String? {
        if (ptr == 0L) return null
        val text = transcript.trim()
        if (text.length < 40) return null          // too little to summarize
        val note = LlamaNative.generate(ptr, SYSTEM, text.take(MAX_CHARS), N_CTX, MAX_TOKENS, threads)
        return note.trim().ifBlank { null }
    }

    fun close() { if (ptr != 0L) LlamaNative.freeModel(ptr) }

    companion object {
        const val MODEL_NAME = "qwen2.5-3b-instruct-q4_k_m.gguf"
        private const val N_CTX = 4096
        private const val MAX_TOKENS = 400
        private const val MAX_CHARS = 9000          // ~2500 tokens, leaves room for the note
        private const val SYSTEM =
            "Ты ассистент, который делает краткую деловую выжимку разговора на русском языке. " +
                "На основе текста выдели: тему, ключевые договорённости, задачи (кто что делает) и сроки, " +
                "важные цифры и суммы. Пиши кратко, по делу, маркированным списком. " +
                "Используй только факты из текста, ничего не придумывай."

        fun modelFile(context: Context): File =
            File(File(context.filesDir, "models").apply { mkdirs() }, MODEL_NAME)
        fun modelReady(context: Context): Boolean = modelFile(context).exists()
    }
}
