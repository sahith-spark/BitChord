package com.music.bitchord.playback

import com.music.bitchord.playback.audio.AudioBlock
import com.music.bitchord.playback.karaoke.FastVocalCut
import com.music.bitchord.playback.karaoke.StemSeparator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.sqrt

class EvaVocalIntegrationTest {
    @Test fun stereoPcmThroughBuiltInEngine() {
        val rate = 48000
        val frames = 3 * rate
        val input = FloatArray(frames * 2) { i ->
            (1..8).sumOf { h -> 0.1 / h * sin(2 * PI * 180 * h * (i / 2) / rate) }.toFloat()
        }
        val out = FloatArray(input.size)
        val processor = KaraokeProcessor().apply {
            configure(rate, 2)
            enabled = true
            fastMode = true
            levels = FloatArray(StemSeparator.STEMS) { 1f }.also { it[StemSeparator.VOCALS] = 0f }
        }
        val capacity = 480
        for (from in 0 until frames step capacity) {
            val block = AudioBlock(channelCount = 2, capacityFrames = capacity).apply { reset(capacity) }
            input.copyInto(block.samples, 0, from * 2, (from + capacity) * 2)
            processor.process(block)
            block.samples.copyInto(out, from * 2, 0, capacity * 2)
        }
        assertTrue(processor.running)
        assertEquals(FastVocalCut.LATENCY * 1000000L / rate, processor.latencyUs)
        var inPower = 0.0
        var outPower = 0.0
        for (i in rate * 2 until out.size) {
            val x = input[i - FastVocalCut.LATENCY * 2]
            inPower += x * x
            outPower += out[i] * out[i]
        }
        assertTrue(sqrt(outPower / inPower) < 0.65)
    }
}
