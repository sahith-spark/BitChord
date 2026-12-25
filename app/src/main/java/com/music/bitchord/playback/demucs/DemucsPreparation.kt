package com.music.bitchord.playback.demucs

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.widget.Toast
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest

class DemucsPreparation(context: Context) {

    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())

    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO
    )

    private val root = File(
        app.cacheDir,
        "eva_demucs_cache_v1"
    )

    private val sources = listOf(
        "drums", "bass", "other",
        "vocals", "guitar", "piano"
    )

    private val requested =
        MutableStateFlow<List<Uri>>(emptyList())

    private var lastReport = -12000L

    sealed interface State {

        data class Preparing(
            val progress: Float,
            val stage: String
        ) : State

        data class Ready(
            val directory: File,
            val stems: Map<String, File>,
            val frames: Long
        ) : State

        data class Failed(
            val message: String
        ) : State
    }

    private val mutableStates =
        MutableStateFlow<Map<Uri, State>>(emptyMap())

    val states = mutableStates.asStateFlow()

    init {
        scope.launch {

            requested.collectLatest { queue ->

                mutableStates.update { previous ->
                    previous.filterKeys { it in queue }
                }

                for (uri in queue) {

                    currentCoroutineContext().ensureActive()

                    try {

                        val result = prepare(uri)

                        publish(uri, result)

                    } catch (e: CancellationException) {

                        currentCoroutineContext().ensureActive()

                        fail(
                            uri,
                            "Engine cancelled: ${
                                e.message ?: "Unknown reason"
                            }",
                            e
                        )

                    } catch (e: LinkageError) {

                        fail(
                            uri,
                            "Native engine: ${
                                e.message ?: e.javaClass.simpleName
                            }",
                            e
                        )

                    } catch (e: Exception) {

                        fail(
                            uri,
                            e.message ?: e.javaClass.simpleName,
                            e
                        )
                    }
                }
            }
        }
    }

    fun follow(
        enabled: Boolean,
        current: Uri?,
        next: Uri?
    ) {

        requested.value = if (enabled) {

            listOfNotNull(current, next)
                .filter {
                    it.scheme == "file" ||
                    it.scheme == "content"
                }
                .distinct()

        } else {
            emptyList()
        }
    }

    fun ready(uri: Uri): State.Ready? {

        return states.value[uri] as? State.Ready
    }

    fun close() {

        scope.cancel()
        main.removeCallbacksAndMessages(null)
    }

    private fun report(
        uri: Uri,
        message: String,
        force: Boolean = false
    ) {

        if (requested.value.firstOrNull() != uri) {
            return
        }

        val now = SystemClock.elapsedRealtime()

        if (!force && now - lastReport < 12000L) {
            return
        }

        lastReport = now

        Log.i(TAG, message)

        main.post {

            if (requested.value.firstOrNull() == uri) {

                Toast.makeText(
                    app,
                    message.take(220),
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun fail(
        uri: Uri,
        message: String,
        error: Throwable
    ) {

        Log.e(TAG, message, error)

        publish(
            uri,
            State.Failed(message)
        )
    }

    private fun publish(
        uri: Uri,
        state: State
    ) {

        mutableStates.update { old ->

            if (uri in requested.value) {
                old + (uri to state)
            } else {
                old
            }
        }

        when (state) {

            is State.Preparing -> {

                val percent =
                    (state.progress * 100f)
                        .toInt()
                        .coerceIn(0, 100)

                report(
                    uri,
                    "Demucs $percent%: ${state.stage}"
                )
            }

            is State.Ready -> {

                report(
                    uri,
                    "Demucs ready: all six stems",
                    force = true
                )
            }

            is State.Failed -> {

                report(
                    uri,
                    "Demucs error: ${state.message}",
                    force = true
                )
            }
        }
    }

    private suspend fun separateWithRecovery(
        uri: Uri
    ): DemucsSeparationController.Result {

        var stage = "Initializing"
        var fraction = 0f

        suspend fun attempt(
            gpu: Boolean
        ): DemucsSeparationController.Result {

            stage = "Initializing"
            fraction = 0f

            return DemucsSeparationController.separate(
                context = app,
                uri = uri,
                gpu = gpu
            ) { progress, label ->

                stage = label
                fraction = progress

                val backend =
                    if (gpu) "GPU/CPU" else "CPU"

                publish(
                    uri,
                    State.Preparing(
                        progress.coerceIn(0f, 1f),
                        "$backend: $label"
                    )
                )
            }
        }

        try {

            return attempt(true)

        } catch (e: Exception) {

            currentCoroutineContext().ensureActive()

            val reason =
                e.message ?: e.javaClass.simpleName

            Log.e(
                TAG,
                "First attempt failed at $stage: $reason",
                e
            )

            val computeFailure =
                fraction >= 0.19f ||
                reason.contains("GPU", true) ||
                reason.contains("Vulkan", true)

            if (!computeFailure) {

                throw IllegalStateException(
                    "$stage: $reason",
                    e
                )
            }

            report(
                uri,
                "Demucs retry: CPU mode",
                force = true
            )
        }

        try {

            return attempt(false)

        } catch (e: Exception) {

            currentCoroutineContext().ensureActive()

            throw IllegalStateException(
                "CPU $stage: ${
                    e.message ?: e.javaClass.simpleName
                }",
                e
            )
        }
    }

    private suspend fun prepare(
        uri: Uri
    ): State.Ready {

        check(
            root.mkdirs() ||
            root.isDirectory
        ) {
            "Cannot create cache directory"
        }

        publish(
            uri,
            State.Preparing(
                0f,
                "Checking local audio"
            )
        )

        val key = fingerprint(uri)

        val destination = File(root, key)

        readReady(destination)?.let {

            destination.setLastModified(
                System.currentTimeMillis()
            )

            return it
        }

        check(
            DemucsSeparationController.isAvailable(app)
        ) {
            "Built-in Demucs engine unavailable"
        }

        check(
            root.usableSpace >= MIN_FREE
        ) {
            "Keep at least 1 GB free storage"
        }

        check(
            cacheBytes() < MAX_CACHE
        ) {
            "Demucs cache is full"
        }

        val result = separateWithRecovery(uri)

        try {

            currentCoroutineContext().ensureActive()

            val generated = requireNotNull(
                readReady(result.directory)
            ) {
                "Invalid six-stem WAV output"
            }

            val bytes = generated.stems
                .values
                .sumOf { it.length() }

            check(
                cacheBytes() + bytes <= MAX_CACHE
            ) {
                "Demucs cache limit reached"
            }

            if (destination.exists()) {

                check(
                    destination.deleteRecursively()
                ) {
                    "Cannot replace old stem cache"
                }
            }

            check(
                result.directory.renameTo(destination)
            ) {
                "Cannot save stem cache"
            }

            return requireNotNull(
                readReady(destination)
            ) {
                "Cannot reopen generated stems"
            }

        } finally {

            if (result.directory.exists()) {

                result.directory.deleteRecursively()
            }
        }
    }

    private suspend fun fingerprint(
        uri: Uri
    ): String {

        val context = currentCoroutineContext()

        val digest =
            MessageDigest.getInstance("SHA-256")

        digest.update(
            "htdemucs6s-5c90dfd2-v1"
                .toByteArray(Charsets.UTF_8)
        )

        val input = requireNotNull(
            app.contentResolver.openInputStream(uri)
        ) {
            "Cannot access original audio file"
        }

        input.use {

            val buffer = ByteArray(256 * 1024)

            while (true) {

                context.ensureActive()

                val count = it.read(buffer)

                if (count < 0) break

                digest.update(buffer, 0, count)
            }
        }

        return digest.digest()
            .joinToString("") {
                "%02x".format(it.toInt() and 255)
            }
    }

    private fun cacheBytes(): Long {

        return root.walkTopDown()
            .filter { it.isFile }
            .sumOf { it.length() }
    }

    private fun readReady(
        directory: File
    ): State.Ready? {

        if (!directory.isDirectory) {
            return null
        }

        val folder = File(directory, "stems")

        val files = sources.associateWith {
            File(folder, "$it.wav")
        }

        val frames = files.values.map {
            wavFrames(it)
        }

        if (frames.any { it <= 0L }) {
            return null
        }

        if (frames.distinct().size != 1) {
            return null
        }

        return State.Ready(
            directory = directory,
            stems = files,
            frames = frames.first()
        )
    }

    private fun wavFrames(
        file: File
    ): Long {

        if (!file.isFile || file.length() < 44L) {
            return -1L
        }

        return runCatching {

            RandomAccessFile(file, "r").use { wav ->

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

                var validFormat = false
                var dataBytes = -1L

                while (
                    wav.filePointer + 8L <= wav.length()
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

                            validFormat =
                                format == 1 &&
                                channels == 2 &&
                                rate == 44100L &&
                                alignment == 4 &&
                                bits == 16
                        }

                        "data" -> {
                            dataBytes = size
                        }
                    }

                    if (
                        validFormat &&
                        dataBytes > 0L
                    ) {
                        break
                    }

                    val end =
                        start + size + (size % 2L)

                    require(end <= wav.length())

                    wav.seek(end)
                }

                require(validFormat)
                require(dataBytes > 0L)
                require(dataBytes % 4L == 0L)

                dataBytes / 4L
            }

        }.getOrDefault(-1L)
    }

    companion object {

        private const val TAG = "EVA-Demucs"

        private const val MAX_CACHE =
            1024L * 1024L * 1024L

        private const val MIN_FREE =
            1024L * 1024L * 1024L
    }
}
