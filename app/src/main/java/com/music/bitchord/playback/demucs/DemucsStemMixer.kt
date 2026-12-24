package com.music.bitchord.playback.demucs

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import kotlin.math.abs
import kotlin.math.min

class DemucsStemMixer private constructor(
    private val stems: Array<ByteBuffer>,
    val totalFrames: Long
) {

    private val gains = FloatArray(6) { 1f }

    private var wet = 0f

    fun reset() {
        gains.fill(1f)
        wet = 0f
    }

    fun mix(
        samples: FloatArray,
        frameCount: Int,
        sampleRate: Int,
        trackUs: Long,
        levels: FloatArray
    ): Boolean {

        if (
            sampleRate <= 0 ||
            frameCount <= 0 ||
            trackUs < 0L ||
            levels.size != 6 ||
            frameCount > samples.size / 2
        ) {
            return false
        }

        val start =
            trackUs.toDouble() *
                MODEL_RATE / 1_000_000.0

        val step =
            MODEL_RATE.toDouble() / sampleRate

        val end =
            start + (frameCount - 1) * step

        if (
            start < 0.0 ||
            end >= totalFrames.toDouble()
        ) {
            return false
        }

        var needsMix = false

        for (stem in 0 until 6) {

            if (!levels[stem].isFinite()) {
                return false
            }

            if (abs(levels[stem] - 1f) > 0.0001f) {
                needsMix = true
            }
        }

        val targetWet =
            if (needsMix) 1f else 0f

        val smoothing =
            (100f / sampleRate)
                .coerceAtMost(1f)

        if (!needsMix && wet == 0f) {
            gains.fill(1f)
            return true
        }

        for (frame in 0 until frameCount) {

            wet = approach(
                wet,
                targetWet,
                smoothing
            )

            val sourcePosition =
                start + frame * step

            val index =
                sourcePosition.toLong()

            val next =
                min(index + 1L, totalFrames - 1L)

            val fraction =
                (sourcePosition - index).toFloat()

            var left = 0f
            var right = 0f

            for (stem in 0 until 6) {

                gains[stem] = approach(
                    gains[stem],
                    levels[stem].coerceIn(0f, 1f),
                    smoothing
                )

                val gain = gains[stem]

                if (gain == 0f) continue

                val data = stems[stem]

                val a = (index * 4L).toInt()
                val b = (next * 4L).toInt()

                val l0 =
                    data.getShort(a) / 32768f

                val r0 =
                    data.getShort(a + 2) / 32768f

                val l1 =
                    data.getShort(b) / 32768f

                val r1 =
                    data.getShort(b + 2) / 32768f

                left += (
                    l0 + (l1 - l0) * fraction
                ) * gain

                right += (
                    r0 + (r1 - r0) * fraction
                ) * gain
            }

            val offset = frame * 2

            val originalLeft =
                samples[offset]

            val originalRight =
                samples[offset + 1]

            samples[offset] =
                originalLeft * (1f - wet) +
                    left * wet

            samples[offset + 1] =
                originalRight * (1f - wet) +
                    right * wet
        }

        return true
    }

    private fun approach(
        current: Float,
        target: Float,
        step: Float
    ): Float {

        return when {

            current < target ->
                minOf(current + step, target)

            current > target ->
                maxOf(current - step, target)

            else -> target
        }
    }

    companion object {

        const val MODEL_RATE = 44100

        val SOURCES = listOf(
            "drums",
            "bass",
            "other",
            "vocals",
            "guitar",
            "piano"
        )

        const val DRUMS = 0
        const val BASS = 1
        const val OTHER = 2
        const val VOCALS = 3
        const val GUITAR = 4
        const val PIANO = 5

        private data class Wave(
            val data: ByteBuffer,
            val frames: Long
        )

        // Call on a background thread.
        fun open(
            files: Map<String, File>
        ): DemucsStemMixer {

            val waves = SOURCES.map { name ->

                val file = requireNotNull(
                    files[name]
                ) {
                    "Missing stem: $name"
                }

                openWave(file)
            }

            val frames = waves.first().frames

            require(
                waves.all {
                    it.frames == frames
                }
            ) {
                "Stem lengths do not match"
            }

            return DemucsStemMixer(
                stems = waves.map {
                    it.data
                }.toTypedArray(),
                totalFrames = frames
            )
        }

        private fun openWave(
            file: File
        ): Wave {

            return RandomAccessFile(
                file, "r"
            ).use { wav ->

                fun tag(): String {

                    val bytes = ByteArray(4)
                    wav.readFully(bytes)

                    return String(
                        bytes,
                        Charsets.US_ASCII
                    )
                }

                fun u16(): Int =
                    java.lang.Short.reverseBytes(
                        wav.readShort()
                    ).toInt() and 65535

                fun u32(): Long =
                    java.lang.Integer.reverseBytes(
                        wav.readInt()
                    ).toLong() and 0xffffffffL

                require(tag() == "RIFF")
                u32()
                require(tag() == "WAVE")

                var formatValid = false
                var dataOffset = -1L
                var dataSize = -1L

                while (
                    wav.filePointer + 8L <=
                    wav.length()
                ) {

                    val chunk = tag()
                    val size = u32()
                    val start = wav.filePointer

                    require(
                        size <= wav.length() - start
                    )

                    when (chunk) {

                        "fmt " -> {

                            require(size >= 16L)

                            val format = u16()
                            val channels = u16()
                            val rate = u32()

                            u32()

                            val alignment = u16()
                            val bits = u16()

                            formatValid =
                                format == 1 &&
                                channels == 2 &&
                                rate == MODEL_RATE.toLong() &&
                                alignment == 4 &&
                                bits == 16
                        }

                        "data" -> {

                            dataOffset = start
                            dataSize = size
                        }
                    }

                    if (
                        formatValid &&
                        dataOffset >= 0L
                    ) {
                        break
                    }

                    val nextChunk =
                        start + size + (size % 2L)

                    require(
                        nextChunk <= wav.length()
                    )

                    wav.seek(nextChunk)
                }

                require(formatValid)

                require(dataOffset >= 0L)

                require(
                    dataSize > 0L &&
                    dataSize <= Int.MAX_VALUE.toLong() &&
                    dataSize % 4L == 0L
                )

                val mapped = wav.channel.map(
                    FileChannel.MapMode.READ_ONLY,
                    dataOffset,
                    dataSize
                )

                val data = mapped.order(
                    ByteOrder.LITTLE_ENDIAN
                )

                Wave(
                    data,
                    dataSize / 4L
                )
            }
        }
    }
}
