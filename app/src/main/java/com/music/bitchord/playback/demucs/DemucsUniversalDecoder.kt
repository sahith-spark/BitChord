package com.music.bitchord.playback.demucs

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.decoder.ffmpeg.FfmpegAudioDecoder
import androidx.media3.decoder.ffmpeg.FfmpegLibrary
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.DiscardingTrackOutput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import com.music.bitchord.playback.smart.LocalAudioSource
import java.io.ByteArrayOutputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.EOFException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CancellationException

@androidx.media3.common.util.UnstableApi
object DemucsUniversalDecoder {

    fun decode(
        context: Context,
        uri: Uri,
        destination: File,
        cancelled: () -> Boolean = { false }
    ): DemucsPcmDecoder.Result {

        try {
            return DemucsPcmDecoder.decode(
                context, uri, destination, cancelled
            )
        } catch (e: CancellationException) {
            throw e
        } catch (platformError: Exception) {

            if (cancelled()) {
                throw CancellationException()
            }

            try {
                return decodeFfmpeg(
                    context,
                    uri,
                    destination,
                    cancelled
                )
            } catch (e: Exception) {
                e.addSuppressed(platformError)
                throw e
            }
        }
    }

    private fun decodeFfmpeg(
        context: Context,
        uri: Uri,
        destination: File,
        cancelled: () -> Boolean
    ): DemucsPcmDecoder.Result {

        check(FfmpegLibrary.isAvailable()) {
            "FFmpeg library unavailable"
        }

        val source = requireNotNull(
            LocalAudioSource.open(
                context.contentResolver, uri
            )
        ) {
            "Cannot access local audio file"
        }

        val parent = destination.absoluteFile.parentFile!!
        parent.mkdirs()

        val temp = File.createTempFile(
            "eva_ffmpeg_", ".part", parent
        )

        val extractors =
            DefaultExtractorsFactory().createExtractors()

        try {
            source.use { media ->

                fun inputAt(
                    start: Long
                ): DefaultExtractorInput {

                    var position = start

                    val reader = DataReader {
                        buffer, offset, length ->

                        val count = media.readAt(
                            position,
                            buffer,
                            offset,
                            length
                        )

                        if (count > 0) {
                            position += count.toLong()
                        }

                        count
                    }

                    return DefaultExtractorInput(
                        reader,
                        start,
                        media.size
                    )
                }

                val extractor = extractors.firstOrNull {
                    candidate ->
                    runCatching {
                        candidate.sniff(inputAt(0L))
                    }.getOrDefault(false)
                } ?: error("Unsupported audio container")

                BufferedOutputStream(
                    temp.outputStream(),
                    256 * 1024
                ).use { output ->

                    val sink = PacketSink(
                        output, cancelled
                    )

                    try {

                        var audioId: Int? = null
                        val discard = DiscardingTrackOutput()

                        extractor.init(
                            object : ExtractorOutput {

                                override fun track(
                                    id: Int,
                                    type: Int
                                ): TrackOutput {

                                    if (
                                        type == C.TRACK_TYPE_AUDIO &&
                                        (audioId == null ||
                                         audioId == id)
                                    ) {
                                        audioId = id
                                        return sink
                                    }

                                    return discard
                                }

                                override fun endTracks() = Unit

                                override fun seekMap(
                                    seekMap: SeekMap
                                ) = Unit
                            }
                        )

                        val seek = PositionHolder()
                        var input = inputAt(0L)

                        while (true) {

                            if (cancelled()) {
                                throw CancellationException()
                            }

                            when (
                                extractor.read(input, seek)
                            ) {
                                Extractor.RESULT_END_OF_INPUT ->
                                    break

                                Extractor.RESULT_SEEK ->
                                    input = inputAt(
                                        seek.position
                                    )
                            }
                        }

                        sink.finish()

                        check(sink.frames > 0)
                        check(sink.sampleRate > 0)

                        output.flush()

                        check(
                            temp.length() ==
                                sink.frames * 8L
                        )

                        if (destination.exists()) {
                            check(destination.delete())
                        }

                        check(temp.renameTo(destination))

                        return DemucsPcmDecoder.Result(
                            destination,
                            sink.sampleRate,
                            2,
                            sink.frames
                        )

                    } finally {
                        sink.close()
                    }
                }
            }
        } finally {
            extractors.forEach {
                runCatching { it.release() }
            }
            temp.delete()
        }
    }

    private class PacketSink(
        private val output: BufferedOutputStream,
        private val cancelled: () -> Boolean
    ) : TrackOutput {

        private var decoder: FfmpegAudioDecoder? = null
        private var activeFormat: Format? = null

        private val pending =
            ByteArrayOutputStream()

        var frames = 0L
            private set

        var sampleRate = 0
            private set

        private var channels = 0
        private var ended = false

        override fun format(format: Format) {

            if (decoder != null) {
                check(activeFormat == format) {
                    "Audio format changed"
                }
                return
            }

            val mime = requireNotNull(
                format.sampleMimeType
            )

            check(format.drmInitData == null) {
                "Protected audio unsupported"
            }

            check(FfmpegLibrary.supportsFormat(mime)) {
                "Unsupported codec: $mime"
            }

            decoder = FfmpegAudioDecoder(
                format,
                4,
                4,
                128 * 1024,
                true
            )

            activeFormat = format
        }

        override fun sampleData(
            input: DataReader,
            length: Int,
            allowEndOfInput: Boolean,
            sampleDataPart: Int
        ): Int {

            check(
                sampleDataPart ==
                    TrackOutput.SAMPLE_DATA_PART_MAIN
            )

            if (length == 0) return 0

            val buffer = ByteArray(
                minOf(length, 64 * 1024)
            )

            val count = input.read(
                buffer, 0, buffer.size
            )

            if (count == -1) {
                if (allowEndOfInput) return -1
                throw EOFException()
            }

            append(buffer, count)
            return count
        }

        override fun sampleData(
            data: ParsableByteArray,
            length: Int,
            sampleDataPart: Int
        ) {

            check(
                sampleDataPart ==
                    TrackOutput.SAMPLE_DATA_PART_MAIN
            )

            require(length in 0..MAX_PACKET)

            val buffer = ByteArray(length)
            data.readBytes(buffer, 0, length)

            append(buffer, length)
        }

        private fun append(
            bytes: ByteArray,
            count: Int
        ) {

            check(
                pending.size().toLong() + count <=
                    MAX_PACKET.toLong()
            ) {
                "Audio packet too large"
            }

            pending.write(bytes, 0, count)
        }

        override fun sampleMetadata(
            timeUs: Long,
            flags: Int,
            size: Int,
            offset: Int,
            cryptoData: TrackOutput.CryptoData?
        ) {

            check(cryptoData == null) {
                "Encrypted audio unsupported"
            }

            val data = pending.toByteArray()

            require(size >= 0 && offset >= 0)
            require(
                size.toLong() + offset ==
                    data.size.toLong()
            )

            pending.reset()

            if (offset > 0) {
                pending.write(data, size, offset)
            }

            if (size == 0) return

            queue(data, size, timeUs, false)
        }

        private fun queue(
            data: ByteArray,
            size: Int,
            timeUs: Long,
            eos: Boolean
        ) {

            val dec = requireNotNull(decoder)

            val started =
                SystemClock.elapsedRealtime()

            while (true) {

                checkCancellation()
                drain()

                val input = dec.dequeueInputBuffer()

                if (input != null) {

                    input.clear()
                    input.timeUs = timeUs

                    if (eos) {
                        input.addFlag(
                            C.BUFFER_FLAG_END_OF_STREAM
                        )
                    } else {
                        input.ensureSpaceForWrite(size)
                        requireNotNull(input.data)
                            .put(data, 0, size)
                    }

                    input.flip()
                    dec.queueInputBuffer(input)

                    return
                }

                check(
                    SystemClock.elapsedRealtime() -
                        started < 30000
                ) {
                    "FFmpeg input stalled"
                }

                Thread.sleep(2)
            }
        }

        private fun drain() {

            val dec = requireNotNull(decoder)

            while (true) {

                checkCancellation()

                val buffer =
                    dec.dequeueOutputBuffer() ?: break

                try {

                    if (buffer.isEndOfStream) {
                        ended = true
                        continue
                    }

                    val rate = dec.sampleRate
                    val count = dec.channelCount

                    require(rate > 0)

                    require(count in 1..2) {
                        "Multichannel audio unsupported"
                    }

                    if (frames > 0) {
                        check(
                            rate == sampleRate &&
                            count == channels
                        )
                    }

                    sampleRate = rate
                    channels = count

                    val pcm = requireNotNull(
                        buffer.data
                    ).duplicate().order(
                        ByteOrder.LITTLE_ENDIAN
                    )

                    val frameSize = channels * 4

                    require(
                        pcm.remaining() % frameSize == 0
                    )

                    val frameCount =
                        pcm.remaining() / frameSize

                    val stereo = ByteBuffer.allocate(
                        frameCount * 8
                    ).order(ByteOrder.LITTLE_ENDIAN)

                    repeat(frameCount) {

                        val left = pcm.float

                        val right =
                            if (channels == 2) {
                                pcm.float
                            } else left

                        require(
                            left.isFinite() &&
                            right.isFinite()
                        )

                        stereo.putFloat(left)
                        stereo.putFloat(right)
                    }

                    output.write(stereo.array())

                    frames += frameCount.toLong()

                } finally {
                    buffer.release()
                }
            }
        }

        fun finish() {

            check(pending.size() == 0)

            queue(
                ByteArray(0),
                0,
                0L,
                true
            )

            val started =
                SystemClock.elapsedRealtime()

            while (!ended) {

                checkCancellation()
                drain()

                check(
                    SystemClock.elapsedRealtime() -
                        started < 30000
                ) {
                    "FFmpeg output stalled"
                }

                if (!ended) Thread.sleep(2)
            }
        }

        private fun checkCancellation() {
            if (cancelled()) {
                throw CancellationException()
            }
        }

        fun close() {
            decoder?.release()
            decoder = null
        }

        companion object {
            private const val MAX_PACKET =
                16 * 1024 * 1024
        }
    }
}
