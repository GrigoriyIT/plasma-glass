package local.recorder.audio

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Writes one session to an AAC-LC .m4a file via the platform encoder (no native libs).
 * Same surface as the WAV writer: [write] PCM16 frames, [close] finalizes the file.
 *
 * ~16 kHz speech at 24 kbps is about a quarter the size of PCM16 WAV and still clean
 * for voice. The encoder is driven synchronously on the caller's capture thread.
 */
class AacSessionWriter(
    private val file: File,
    private val sampleRate: Int,
    bitRate: Int = 24_000,
) {
    private val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
    private val muxer = MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    private val info = MediaCodec.BufferInfo()

    private var trackIndex = -1
    private var muxerStarted = false
    private var totalSamples = 0L
    private var closed = false

    val path: String get() = file.absolutePath
    var bytesWritten: Int = 0
        private set

    init {
        val format = MediaFormat.createAudioFormat(
            MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 1,
        ).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16 * 1024)
        }
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()
    }

    fun write(frame: ShortArray, length: Int) {
        val pcm = ByteBuffer.allocate(length * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until length) pcm.putShort(frame[i])
        pcm.flip()
        feed(pcm, endOfStream = false)
    }

    fun close() {
        if (closed) return
        closed = true
        feed(ByteBuffer.allocate(0), endOfStream = true)
        drain(endOfStream = true)
        codec.stop(); codec.release()
        if (muxerStarted) muxer.stop()
        muxer.release()
    }

    /** Queue one PCM chunk into the encoder, then pull whatever it produced. */
    private fun feed(pcm: ByteBuffer, endOfStream: Boolean) {
        val inIndex = codec.dequeueInputBuffer(10_000)
        if (inIndex >= 0) {
            val inBuf = codec.getInputBuffer(inIndex)!!
            inBuf.clear()
            val bytes = pcm.remaining()
            inBuf.put(pcm)
            val ptUs = totalSamples * 1_000_000L / sampleRate
            if (endOfStream) {
                codec.queueInputBuffer(inIndex, 0, 0, ptUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            } else {
                codec.queueInputBuffer(inIndex, 0, bytes, ptUs, 0)
                totalSamples += bytes / 2
            }
        }
        drain(endOfStream)
    }

    private fun drain(endOfStream: Boolean) {
        while (true) {
            val outIndex = codec.dequeueOutputBuffer(info, if (endOfStream) 10_000 else 0)
            when {
                outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    trackIndex = muxer.addTrack(codec.outputFormat)
                    muxer.start()
                    muxerStarted = true
                }
                outIndex < 0 -> return   // no output ready
                else -> {
                    val outBuf = codec.getOutputBuffer(outIndex)!!
                    val isConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                    if (info.size > 0 && !isConfig && muxerStarted) {
                        outBuf.position(info.offset)
                        outBuf.limit(info.offset + info.size)
                        muxer.writeSampleData(trackIndex, outBuf, info)
                        bytesWritten += info.size
                    }
                    codec.releaseOutputBuffer(outIndex, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                }
            }
        }
    }
}
