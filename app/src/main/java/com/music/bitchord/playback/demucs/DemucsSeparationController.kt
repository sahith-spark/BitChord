package com.music.bitchord.playback.demucs

import android.app.ActivityManager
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
import java.util.Locale
import java.util.concurrent.CancellationException

object DemucsSeparationController {
    private const val TAG = "EVA-Demucs"
    private const val MODEL_NAME = "5c90dfd2.safetensors"
    private const val MODEL_HASH = "d2a1745f0744721f6b8ca5bf469b67c651ea5ed1b52998cab033b2158609d411"
    private const val MIB = 1024L * 1024L
    private val mutex = Mutex()

    // Access only while holding mutex. Verify the model once per process,
    // and verify again whenever its file metadata changes.
    private data class ModelStamp(val path: String, val bytes: Long, val modified: Long)
    private var verifiedModel: ModelStamp? = null

    data class Result(
        val directory: File,
        val stems: Map<String, File>,
        val durationSeconds: Double,
        val processingMillis: Long,
        val computeInfo: String
    ) {
        val speed: Double
            get() = durationSeconds * 1000.0 / processingMillis.coerceAtLeast(1L)
    }

    fun isAvailable(context: Context): Boolean {
        if (!Process.is64Bit()) return false
        if (!Build.SUPPORTED_ABIS.contains("arm64-v8a")) return false
        val library = File(context.applicationInfo.nativeLibraryDir, "libsdengine_jni.so")
        val hasModel = runCatching {
            context.assets.list("demucs")?.contains(MODEL_NAME) == true
        }.getOrDefault(false)
        return hasModel && (library.isFile || Build.VERSION.SDK_INT >= 26)
    }

    private fun segmentWorkers(context: Context, duration: Double, gpuAttempt: Boolean): Int {
        // CPU recovery uses the conservative one-segment configuration.
        if (!gpuAttempt || duration < 20.0) return 1
        val info = runCatching {
            val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            ActivityManager.MemoryInfo().also { manager.getMemoryInfo(it) }
        }.getOrNull() ?: return 1
        // The upstream engine needs about 600 MiB per segment. Keep a
        // substantial margin for Android, playback, native weights and GPU.
        return if (!info.lowMemory &&
            info.totalMem >= 5120L * MIB &&
            info.availMem >= maxOf(2560L * MIB, info.threshold + 1536L * MIB)
        ) 2 else 1
    }

    suspend fun separate(
        context: Context,
        uri: Uri,
        gpu: Boolean = true,
        onProgress: (Float, String) -> Unit = { _, _ -> }
    ): Result = withContext(Dispatchers.IO) {
        val taskContext = currentCoroutineContext()
        val app = context.applicationContext
        mutex.withLock {
            taskContext.ensureActive()
            check(isAvailable(app)) { "Demucs engine is not bundled" }
            val root = File(app.cacheDir, "eva_demucs")
            check(root.mkdirs() || root.isDirectory)
            val work = File.createTempFile("track_", ".tmp", root)
            check(work.delete())
            check(work.mkdir())
            val raw = File(work, "source.f32")
            val prepared = File(work, "prepared.f32")
            val output = File(work, "stems")
            val started = SystemClock.elapsedRealtime()
            var success = false
            try {
                check(output.mkdir())
                onProgress(0.01f, "Loading model")
                val model = installModel(app) { !taskContext.isActive }
                taskContext.ensureActive()
                NativeEngine.loadModel(model.absolutePath)

                // 0 selects all available cores in the pinned native engine.
                // Keep the existing four-core limit for the CPU recovery path.
                val computeThreads = if (gpu) 0 else 4
                val backend = NativeEngine.computeInfo(gpu = gpu, computeThreads = computeThreads)
                Log.i(TAG, backend)
                onProgress(0.05f, "Decoding audio")
                val decoded = DemucsUniversalDecoder.decode(app, uri, raw) { !taskContext.isActive }
                taskContext.ensureActive()
                onProgress(0.12f, "Preparing stereo audio")
                NativeEngine.prepareInput(
                    raw = raw.absolutePath,
                    sampleRate = decoded.sampleRate,
                    channels = decoded.channels,
                    out = prepared.absolutePath
                ) { fraction, stage ->
                    if (!taskContext.isActive) false else {
                        onProgress(0.12f + fraction.coerceIn(0f, 1f) * 0.08f, stage)
                        true
                    }
                }
                check(prepared.length() > 0L)
                raw.delete()
                taskContext.ensureActive()
                val stats = NativeEngine.analyze(prepared.absolutePath)
                check(stats.durationSec.isFinite() && stats.durationSec > 0.0)

                val workers = segmentWorkers(app, stats.durationSec, gpu)
                val label = "$workers seg | $backend"
                Log.i(TAG, "Separation configuration: $label")
                // Enter inference stage before the call, so the existing
                // preparation recovery can handle eligible native failures.
                onProgress(0.20f, label)
                NativeEngine.separate(
                    prepared = prepared.absolutePath,
                    outDir = output.absolutePath,
                    selected = NativeEngine.SOURCES.toSet(),
                    threads = workers,
                    computeThreads = computeThreads,
                    gpu = gpu
                ) { fraction, stage ->
                    if (!taskContext.isActive) false else {
                        val elapsed = (SystemClock.elapsedRealtime() - started) / 1000L
                        onProgress(0.20f + fraction.coerceIn(0f, 1f) * 0.79f,
                            "$label | ${elapsed}s | $stage")
                        true
                    }
                }
                taskContext.ensureActive()
                val stems = NativeEngine.SOURCES.associateWith { name ->
                    File(output, "$name.wav").also { file ->
                        check(validWav(file)) { "Invalid stem: $name" }
                    }
                }
                prepared.delete()
                val result = Result(
                    directory = work,
                    stems = stems,
                    durationSeconds = stats.durationSec,
                    processingMillis = SystemClock.elapsedRealtime() - started,
                    computeInfo = label
                )
                val summary = String.format(Locale.US, "Six stems ready: %.1fs | %.2fx",
                    result.processingMillis / 1000.0, result.speed)
                onProgress(1f, summary)
                Log.i(TAG, "$summary | $label")
                success = true
                result
            } finally {
                raw.delete()
                prepared.delete()
                if (!success) work.deleteRecursively()
            }
        }
    }

    private fun stamp(file: File) = ModelStamp(file.absolutePath, file.length(), file.lastModified())

    private fun installModel(context: Context, cancelled: () -> Boolean): File {
        val directory = File(context.filesDir, "eva_demucs_model")
        check(directory.mkdirs() || directory.isDirectory)
        val model = File(directory, MODEL_NAME)
        if (cancelled()) throw CancellationException()
        if (model.isFile) {
            val current = stamp(model)
            if (current == verifiedModel || sha256(model, cancelled) == MODEL_HASH) {
                verifiedModel = current
                return model
            }
        }
        verifiedModel = null
        val temporary = File(directory, "$MODEL_NAME.part")
        try {
            context.assets.open("demucs/$MODEL_NAME").use { input ->
                temporary.outputStream().use { output ->
                    val buffer = ByteArray(256 * 1024)
                    while (true) {
                        if (cancelled()) throw CancellationException()
                        val count = input.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                    }
                }
            }
            check(sha256(temporary, cancelled) == MODEL_HASH) { "Model checksum mismatch" }
            if (model.exists()) check(model.delete())
            check(temporary.renameTo(model))
            verifiedModel = stamp(model)
            return model
        } finally {
            temporary.delete()
        }
    }

    private fun sha256(file: File, cancelled: () -> Boolean): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(256 * 1024)
            while (true) {
                if (cancelled()) throw CancellationException()
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    private fun validWav(file: File): Boolean {
        if (!file.isFile || file.length() <= 44L) return false
        return file.inputStream().use { input ->
            val header = ByteArray(12)
            var offset = 0
            while (offset < header.size) {
                val count = input.read(header, offset, header.size - offset)
                if (count < 0) return@use false
                offset += count
            }
            String(header, 0, 4, Charsets.US_ASCII) == "RIFF" &&
                String(header, 8, 4, Charsets.US_ASCII) == "WAVE"
        }
    }
}



