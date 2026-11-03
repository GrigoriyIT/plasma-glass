package local.recorder

import android.content.Context
import com.whispercpp.whisper.WhisperContext
import kotlinx.coroutines.runBlocking
import local.recorder.audio.AudioDecoder
import java.io.File

/**
 * Offline speech-to-text via whisper.cpp. Loads the ggml model once; transcribe decodes a
 * session to PCM and runs Whisper. Heavy — callers run it off the main thread (on charge).
 */
class Transcriber(modelPath: String) {
    private val ctx = WhisperContext.createContextFromFile(modelPath)

    fun transcribe(file: File, lang: String = "ru"): String = runBlocking {
        ctx.transcribeData(AudioDecoder.decodeToFloat(file), printTimestamp = false, lang = lang)
    }

    fun close() = runBlocking { ctx.release() }

    companion object {
        const val MODEL_NAME = "ggml-small-q5_1.bin"
        fun modelFile(context: Context): File =
            File(File(context.filesDir, "models").apply { mkdirs() }, MODEL_NAME)
        fun modelReady(context: Context): Boolean = modelFile(context).exists()
    }
}
