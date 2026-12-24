package com.music.bitchord.playback.demucs

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CancellationException

object DemucsSeparationController {

    private const val TAG = "EVA-Demucs"

    private const val MODEL_NAME =
        "5c90dfd2.safetensors"

    private const val MODEL_HASH =
        "d2a1745f0744721f6b8ca5bf469b67c651ea5ed1b52998cab033b2158609d411"

    private val mutex = Mutex()

    data class Result(
        val directory: File,
        val stems: Map<String, File>,
        val durationSeconds: Double,
        val processingMillis: Long,
        val computeInfo: String
    ) {
        val speed: Double
            get() = durationSeconds * 1000.0 /
                processingMillis.coerceAtLeast(1L)
    }

    fun isAvailable(context: Context): Boolean {

        if (!Process.is64Bit()) return false

        if (
            !Build.SUPPORTED_ABIS.contains(
                "arm64-v8a"
            )
        ) return false

        val library = File(
            context.applicationInfo.nativeLibraryDir,
            "libsdengine_jni.so"
        )

        val hasModel = runCatching {
            context.assets.list("demucs")
                ?.contains(MODEL_NAME) == true
        }.getOrDefault(false)

        return hasModel && (
            library.isFile ||
            Build.VERSION.SDK_INT >= 26
        )
    }

    suspend fun separate(
        context: Context,
        uri: Uri,
        gpu: Boolean = true,
        onProgress: (Float, String) -> Unit =
            { _, _ -> }
    ): Result = withContext(Dispatchers.IO) {

        val taskContext = currentCoroutineContext()
        val app = context.applicationContext

        mutex.withLock {

            taskContext.ensureActive()

            check(isAvailable(app)) {
                "Demucs engine is not bundled"
            }

            val root = File(
                app.cacheDir,
                "eva_demucs"
            )

            check(root.mkdirs() || root.isDirectory)

            val work = File.createTempFile(
                "track_", ".tmp", root
            )

            check(work.delete())
            check(work.mkdir())

            val raw = File(work, "source.f32")
            val prepared = File(work, "prepared.f32")
            val output = File(work, "stems")

            check(output.mkdir())

            val started =
                SystemClock.elapsedRealtime()

            var success = false

            try {

                onProgress(0.01f, "Loading model")

                val model = installModel(app) {
                    !taskContext.isActive
                }

                taskContext.ensureActive()

                NativeEngine.loadModel(
                    model.absolutePath
                )

                val backend = NativeEngine.computeInfo(
                    gpu = gpu,
                    computeThreads = 4
                )

                Log.i(TAG, backend)

                onProgress(
                    0.05f,
                    "Decoding audio"
                )

                // Universal decoder:
                // Android MediaCodec + FFmpeg fallback.

                val decoded =
                    DemucsUniversalDecoder.decode(
                        app,
                        uri,
                        raw
                    ) {
                        !taskContext.isActive
                    }

                taskContext.ensureActive()

                onProgress(
                    0.12f,
                    "Preparing stereo audio"
                )

                NativeEngine.prepareInput(
                    raw = raw.absolutePath,
                    sampleRate = decoded.sampleRate,
                    channels = decoded.channels,
                    out = prepared.absolutePath
                ) { fraction, stage ->

                    if (!taskContext.isActive) {
                        false
                    } else {
                        onProgress(
                            0.12f +
                                fraction.coerceIn(
                                    0f, 1f
                                ) * 0.08f,
                            stage
                        )
                        true
                    }
                }

                check(prepared.length() > 0L)

                raw.delete()

                taskContext.ensureActive()

                val stats = NativeEngine.analyze(
                    prepared.absolutePath
                )

                check(
                    stats.durationSec.isFinite() &&
                    stats.durationSec > 0.0
                )

                NativeEngine.separate(
                    prepared = prepared.absolutePath,
                    outDir = output.absolutePath,
                    selected =
                        NativeEngine.SOURCES.toSet(),
                    threads = 1,
                    computeThreads = 4,
                    gpu = gpu
                ) { fraction, stage ->

                    if (!taskContext.isActive) {
                        false
                    } else {

                        onProgress(
                            0.20f +
                                fraction.coerceIn(
                                    0f, 1f
                                ) * 0.79f,
                            stage
                        )

                        true
                    }
                }

                taskContext.ensureActive()

                val stems =
                    NativeEngine.SOURCES.associateWith {
                        name ->

                        File(output, "$name.wav")
                            .also { file ->

                                check(validWav(file)) {
                                    "Invalid stem: $name"
                                }
                            }
                    }

                prepared.delete()

                val result = Result(
                    directory = work,
                    stems = stems,
                    durationSeconds = stats.durationSec,
                    processingMillis =
                        SystemClock.elapsedRealtime() -
                            started,
                    computeInfo = backend
                )

                onProgress(1f, "Six stems ready")

                Log.i(
                    TAG,
                    "Separation complete: " +
                    "${result.speed}x"
                )

                success = true

                result

            } finally {

                raw.delete()
                prepared.delete()

                if (!success) {
                    work.deleteRecursively()
                }
            }
        }
    }

    private fun installModel(
        context: Context,
        cancelled: () -> Boolean
    ): File {

        val directory = File(
            context.filesDir,
            "eva_demucs_model"
        )

        check(
            directory.mkdirs() ||
            directory.isDirectory
        )

        val model = File(directory, MODEL_NAME)

        if (
            model.isFile &&
            sha256(model, cancelled) == MODEL_HASH
        ) {
            return model
        }

        val temporary = File(
            directory,
            "$MODEL_NAME.part"
        )

        try {

            context.assets.open(
                "demucs/$MODEL_NAME"
            ).use { input ->

                temporary.outputStream().use {
                    output ->

                    val buffer =
                        ByteArray(256 * 1024)

                    while (true) {

                        if (cancelled()) {
                            throw CancellationException()
                        }

                        val count = input.read(buffer)

                        if (count < 0) break

                        output.write(
                            buffer, 0, count
                        )
                    }
                }
            }

            check(
                sha256(
                    temporary, cancelled
                ) == MODEL_HASH
            ) {
                "Model checksum mismatch"
            }

            if (model.exists()) {
                check(model.delete())
            }

            check(temporary.renameTo(model))

            return model

        } finally {
            temporary.delete()
        }
    }

    private fun sha256(
        file: File,
        cancelled: () -> Boolean
    ): String {

        val digest =
            MessageDigest.getInstance("SHA-256")

        file.inputStream().use { input ->

            val buffer = ByteArray(256 * 1024)

            while (true) {

                if (cancelled()) {
                    throw CancellationException()
                }

                val count = input.read(buffer)

                if (count < 0) break

                digest.update(buffer, 0, count)
            }
        }

        return digest.digest().joinToString("") {
            "%02x".format(it.toInt() and 255)
        }
    }

    private fun validWav(file: File): Boolean {

        if (!file.isFile || file.length() <= 44L) {
            return false
        }

        return file.inputStream().use { input ->

            val header = ByteArray(12)

            var offset = 0

            while (offset < header.size) {

                val count = input.read(
                    header,
                    offset,
                    header.size - offset
                )

                if (count < 0) return@use false

                offset += count
            }

            String(
                header, 0, 4, Charsets.US_ASCII
            ) == "RIFF" &&
            String(
                header, 8, 4, Charsets.US_ASCII
            ) == "WAVE"
        }
    }
}
