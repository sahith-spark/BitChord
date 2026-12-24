
package com.music.bitchord.playback.karaoke

import android.content.Context
import android.media.MediaDataSource
import android.net.Uri
import android.util.Log
import com.music.bitchord.playback.AudioCache
import com.music.bitchord.playback.smart.AudioDecoder
import com.music.bitchord.playback.smart.AutomixModels
import com.music.bitchord.playback.smart.LocalAudioSource
import com.music.bitchord.playback.smart.MelSpectrogram
import com.music.bitchord.playback.karaoke.TrackMasks.Result
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class KaraokeMasks(context: Context) {

    data class Item(
        val id: String,
        val uri: Uri,
        val durationSeconds: Double
    )

    private val resolver =
        context.applicationContext.contentResolver

    private val separator = StemSeparator(
        modelPath = {
            AutomixModels.path(AutomixModels.STEMS)
        },
        threads = 4,
    )

    @OptIn(
        kotlinx.coroutines.ExperimentalCoroutinesApi::class
    )
    private val scope = CoroutineScope(
        SupervisorJob() +
            Dispatchers.IO.limitedParallelism(1)
    )

    private var order:
        List<Pair<String, TrackMasks>> = emptyList()

    private var job: Job? = null

    @Volatile
    var awaitingModel = false
        private set

    @Synchronized
    fun follow(
        current: Item?,
        next: Item?
    ): Pair<TrackMasks?, TrackMasks?> {

        val held = order.toMap()

        order = listOfNotNull(current, next)
            .distinctBy { it.id }
            .map { item ->

                item.id to (
                    held[item.id] ?: TrackMasks { index ->
                        window(item, index)
                    }
                )
            }

        if (job?.isActive != true) {

            job = scope.launch {

                while (isActive) {

                    val tracks = synchronized(
                        this@KaraokeMasks
                    ) {
                        order.map { it.second }
                    }

                    if (tracks.isEmpty()) {
                        break
                    }

                    if (tracks.none { it.step() }) {
                        delay(IDLE_MS)
                    }
                }
            }
        }

        val byId = order.toMap()

        return current?.let {
            byId[it.id]
        } to next?.let {
            byId[it.id]
        }
    }

    @Synchronized
    fun stop() {

        job?.cancel()
        job = null
        order = emptyList()

        scope.launch {
            separator.close()
        }
    }

    private fun window(
        item: Item,
        index: Int
    ): Result {

        val start =
            index * TrackMasks.STEP_SECONDS

        if (
            item.durationSeconds > 0 &&
            start >= item.durationSeconds
        ) {
            return Result.PastEnd
        }

        if (
            runCatching {
                AutomixModels.path(
                    AutomixModels.STEMS
                )
            }.isFailure
        ) {

            awaitingModel = true

            AutomixModels.downloadKaraoke()

            return Result.NotYet
        }

        awaitingModel = false

        val copy =
            copyOf(item.uri)
                ?: return Result.NotYet

        val began =
            android.os.SystemClock.elapsedRealtime()

        val end =
            start + WINDOW_SECONDS

        val decoded = copy.open()?.use {

            AudioDecoder.decodeRegionStereo(
                it,
                start,
                end
            )

        } ?: return if (!copy.complete) {

            Result.NotYet

        } else if (index > 0) {

            Result.PastEnd

        } else {

            Result.Failed
        }

        val (pcm, realStart) = decoded

        val left = MelSpectrogram.resample(
            pcm.left,
            pcm.sampleRate,
            TrackMasks.MODEL_RATE
        ) ?: return Result.Failed

        val right = MelSpectrogram.resample(
            pcm.right,
            pcm.sampleRate,
            TrackMasks.MODEL_RATE
        ) ?: return Result.Failed

        val wanted = (
            (
                minOf(
                    end,
                    item.durationSeconds.takeIf {
                        it > 0
                    } ?: end
                ) - realStart
            ) * TrackMasks.MODEL_RATE
        ).toInt()

        if (
            !copy.complete &&
            left.size < wanted * 0.98
        ) {
            return Result.NotYet
        }

        val samples = minOf(
            left.size,
            right.size,
            StemSeparator.SEGMENT_SAMPLES
        )

        if (samples == 0) {

            return if (index > 0) {
                Result.PastEnd
            } else {
                Result.Failed
            }
        }

        val leftInput = left.copyOf(samples)
        val rightInput = right.copyOf(samples)

        val preparationMillis =
            android.os.SystemClock.elapsedRealtime() -
                began

        val result = separator.separate(
            leftInput,
            rightInput
        ) ?: return Result.Failed.also {

            Log.w(
                TAG,
                "Stem separation failed: " +
                    "${item.id}, window=$index"
            )
        }

        // Measure sustained processing workload,
        // excluding one-time ONNX session creation.
        // StemSeparator.Result.millis starts after
        // the model session has been initialized.

        val processingMillis =
            preparationMillis +
                result.millis.coerceAtLeast(1L)

        val speed =
            TrackMasks.STEP_SECONDS * 1000.0 /
                processingMillis.coerceAtLeast(1L)

        Log.i(
            TAG,
            "Window=$index, " +
                "Threads=4, " +
                "Preparation=${preparationMillis}ms, " +
                "Separation=${result.millis}ms, " +
                "Total=${processingMillis}ms, " +
                "Speed=${"%.2f".format(speed)}x"
        )

        if (
            samples >=
                StemSeparator.SEGMENT_SAMPLES * 0.9 &&
            KaraokeDevice.record(
                TrackMasks.STEP_SECONDS,
                processingMillis
            ) == KaraokeDevice.Verdict.TooSlow
        ) {

            AutomixModels.deleteKaraoke()

            return Result.Failed
        }

        return Result.Ready(
            TrackMasks.Window(
                realStart,
                result.stems
            )
        )
    }

    private class Copy(
        val complete: Boolean,
        val open: () -> MediaDataSource?
    )

    private fun copyOf(uri: Uri): Copy? {

        if (LocalAudioSource.isLocal(uri)) {

            return Copy(complete = true) {

                LocalAudioSource.open(
                    resolver,
                    uri
                )
            }
        }

        val key =
            AudioCache.cacheKeyOf(uri)

        val rendition =
            AudioCache.renditionsOf(uri)
                .firstOrNull {
                    it.key == key
                } ?: return null

        return Copy(rendition.isComplete) {

            AudioCache.renditionDataSource(
                uri,
                rendition
            )
        }
    }

    companion object {

        private const val TAG = "KaraokeMasks"

        private const val IDLE_MS = 250L

        private const val WINDOW_SECONDS =
            StemSeparator.SEGMENT_SECONDS
    }
}
