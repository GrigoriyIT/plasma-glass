package local.recorder.audio

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Writes one recording session to a WAV file (PCM16 mono). The RIFF/data sizes are
 * patched on [close], so a file left behind by a crash is still a valid prefix we can
 * repair later. WAV keeps stage-1 inspectable; stage-2 swaps this for an Opus encoder.
 */
class SessionWriter(
    private val file: File,
    private val sampleRate: Int,
) {
    private val raf = RandomAccessFile(file, "rw")
    private var dataBytes = 0

    init {
        writeHeaderPlaceholder()
    }

    val path: String get() = file.absolutePath
    var bytesWritten: Int = 0
        private set

    fun write(frame: ShortArray, length: Int) {
        val buf = ByteBuffer.allocate(length * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until length) buf.putShort(frame[i])
        raf.write(buf.array())
        dataBytes += length * 2
        bytesWritten = dataBytes
    }

    fun close() {
        patchSizes()
        raf.close()
    }

    private fun writeHeaderPlaceholder() {
        val channels = 1
        val bitsPerSample = 16
        val byteRate = sampleRate * channels * bitsPerSample / 8
        val blockAlign = channels * bitsPerSample / 8
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray())
        header.putInt(0)                       // RIFF chunk size — patched on close
        header.put("WAVE".toByteArray())
        header.put("fmt ".toByteArray())
        header.putInt(16)                      // fmt chunk size
        header.putShort(1)                     // PCM
        header.putShort(channels.toShort())
        header.putInt(sampleRate)
        header.putInt(byteRate)
        header.putShort(blockAlign.toShort())
        header.putShort(bitsPerSample.toShort())
        header.put("data".toByteArray())
        header.putInt(0)                       // data chunk size — patched on close
        raf.seek(0)
        raf.write(header.array())
    }

    private fun patchSizes() {
        raf.seek(4)
        raf.write(intLe(36 + dataBytes))
        raf.seek(40)
        raf.write(intLe(dataBytes))
    }

    private fun intLe(v: Int) =
        ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array()
}
