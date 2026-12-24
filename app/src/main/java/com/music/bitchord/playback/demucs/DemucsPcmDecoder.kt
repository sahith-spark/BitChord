package com.music.bitchord.playback.demucs

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.SystemClock
import java.io.File
import java.io.BufferedOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CancellationException

object DemucsPcmDecoder {

    data class Result(
        val file: File,
        val sampleRate: Int,
        val channels: Int,
        val frames: Long
    ) {
        val durationSeconds: Double
            get() = frames.toDouble() / sampleRate
    }

    fun decode(
        context: Context,
        uri: Uri,
        destination: File,
        cancelled: () -> Boolean = { false }
    ): Result {

        val extractor = MediaExtractor()
        var activeCodec: MediaCodec? = null

        destination.parentFile?.mkdirs()

        val temp = File.createTempFile(
            "demucs_pcm_",
            ".part",
            destination.absoluteFile.parentFile
        )

        try {
            extractor.setDataSource(context, uri, null)

            val track = (0 until extractor.trackCount)
                .firstOrNull {
                    extractor.getTrackFormat(it)
                        .getString(MediaFormat.KEY_MIME)
                        ?.startsWith("audio/") == true
                } ?: error("No supported audio track")

            extractor.selectTrack(track)

            val format = extractor.getTrackFormat(track)
            val mime = format.getString(
                MediaFormat.KEY_MIME
            ) ?: error("Unknown audio codec")

            val codec = MediaCodec.createDecoderByType(mime)
            activeCodec = codec

            codec.configure(format, null, null, 0)
            codec.start()

            var rate = format.getInteger(
                MediaFormat.KEY_SAMPLE_RATE
            )

            var channels = format.getInteger(
                MediaFormat.KEY_CHANNEL_COUNT
            )

            var encoding = AudioFormat.ENCODING_PCM_16BIT
            var inputDone = false
            var outputDone = false
            var frames = 0L

            var lastProgress = SystemClock.elapsedRealtime()

            val info = MediaCodec.BufferInfo()

            BufferedOutputStream(
                temp.outputStream(),
                256 * 1024
            ).use { output ->

                while (!outputDone) {

                    if (cancelled()) {
                        throw CancellationException()
                    }

                    if (!inputDone) {
                        val index = codec.dequeueInputBuffer(0)

                        if (index >= 0) {
                            val buffer = requireNotNull(
                                codec.getInputBuffer(index)
                            )

                            buffer.clear()

                            val size = extractor.readSampleData(
                                buffer, 0
                            )

                            if (size < 0) {
                                codec.queueInputBuffer(
                                    index, 0, 0, 0,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                )
                                inputDone = true
                            } else {
                                codec.queueInputBuffer(
                                    index, 0, size,
                                    extractor.sampleTime,
                                    0
                                )
                                extractor.advance()
                            }

                            lastProgress =
                                SystemClock.elapsedRealtime()
                        }
                    }

                    val index = codec.dequeueOutputBuffer(
                        info, 10000
                    )

                    when {
                        index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val decoded = codec.outputFormat

                            val newRate = decoded.getInteger(
                                MediaFormat.KEY_SAMPLE_RATE
                            )

                            val newChannels = decoded.getInteger(
                                MediaFormat.KEY_CHANNEL_COUNT
                            )

                            check(
                                frames == 0L ||
                                (rate == newRate &&
                                 channels == newChannels)
                            ) {
                                "Audio format changed midstream"
                            }

                            rate = newRate
                            channels = newChannels

                            encoding = if (
                                decoded.containsKey(
                                    MediaFormat.KEY_PCM_ENCODING
                                )
                            ) {
                                decoded.getInteger(
                                    MediaFormat.KEY_PCM_ENCODING
                                )
                            } else {
                                AudioFormat.ENCODING_PCM_16BIT
                            }

                            require(channels in 1..2) {
                                "Multichannel downmix required"
                            }

                            lastProgress =
                                SystemClock.elapsedRealtime()
                        }

                        index >= 0 -> {
                            try {
                                if (
                                    info.size > 0 &&
                                    info.flags and
                                    MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0
                                ) {
                                    require(channels in 1..2)

                                    val source = requireNotNull(
                                        codec.getOutputBuffer(index)
                                    ).duplicate().apply {
                                        order(ByteOrder.LITTLE_ENDIAN)
                                        position(info.offset)
                                        limit(info.offset + info.size)
                                    }

                                    val bytesPerSample =
                                        sampleBytes(encoding)

                                    val frameBytes =
                                        bytesPerSample * channels

                                    require(
                                        source.remaining() %
                                        frameBytes == 0
                                    )

                                    val count =
                                        source.remaining() / frameBytes

                                    val pcm = ByteBuffer.allocate(
                                        count * 8
                                    ).order(ByteOrder.LITTLE_ENDIAN)

                                    repeat(count) {
                                        val left = readSample(
                                            source, encoding
                                        )

                                        val right =
                                            if (channels == 2) {
                                                readSample(
                                                    source, encoding
                                                )
                                            } else left

                                        require(
                                            left.isFinite() &&
                                            right.isFinite()
                                        )

                                        pcm.putFloat(left)
                                        pcm.putFloat(right)
                                    }

                                    output.write(pcm.array())
                                    frames += count.toLong()
                                }

                                outputDone =
                                    info.flags and
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0

                            } finally {
                                codec.releaseOutputBuffer(
                                    index, false
                                )
                            }

                            lastProgress =
                                SystemClock.elapsedRealtime()
                        }
                    }

                    check(
                        SystemClock.elapsedRealtime() -
                        lastProgress < 30000
                    ) {
                        "Audio decoder stalled"
                    }
                }
            }

            check(rate > 0 && frames > 0)
            check(temp.length() == frames * 8L)

            check(temp.renameTo(destination)) {
                "Cannot save decoded PCM"
            }

            return Result(
                destination,
                rate,
                2,
                frames
            )

        } finally {
            runCatching { activeCodec?.stop() }
            runCatching { activeCodec?.release() }
            runCatching { extractor.release() }
            temp.delete()
        }
    }

    private fun sampleBytes(encoding: Int): Int =
        when (encoding) {
            AudioFormat.ENCODING_PCM_8BIT -> 1
            AudioFormat.ENCODING_PCM_16BIT -> 2
            AudioFormat.ENCODING_PCM_24BIT_PACKED -> 3
            AudioFormat.ENCODING_PCM_32BIT,
            AudioFormat.ENCODING_PCM_FLOAT -> 4
            else -> error("Unsupported PCM: $encoding")
        }

    private fun readSample(
        buffer: ByteBuffer,
        encoding: Int
    ): Float = when (encoding) {

        AudioFormat.ENCODING_PCM_8BIT ->
            ((buffer.get().toInt() and 255) - 128) / 128f

        AudioFormat.ENCODING_PCM_16BIT ->
            buffer.short / 32768f

        AudioFormat.ENCODING_PCM_24BIT_PACKED -> {
            val a = buffer.get().toInt() and 255
            val b = buffer.get().toInt() and 255
            val c = buffer.get().toInt() and 255

            val sample = a or (b shl 8) or (c shl 16)
            val signed = (sample shl 8) shr 8

            signed / 8388608f
        }

        AudioFormat.ENCODING_PCM_32BIT ->
            buffer.int / 2147483648f

        AudioFormat.ENCODING_PCM_FLOAT ->
            buffer.float

        else -> error("Unsupported PCM encoding")
    }
}
