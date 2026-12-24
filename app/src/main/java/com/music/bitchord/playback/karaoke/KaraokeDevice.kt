
package com.music.bitchord.playback.karaoke

import android.app.ActivityManager
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.util.Log
import com.music.bitchord.BuildConfig
import com.music.bitchord.playback.smart.AutomixModels
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

object KaraokeDevice {

    enum class Verdict {
        Unknown, Capable, TooSlow
    }

    private val _verdict =
        MutableStateFlow(Verdict.Unknown)

    val verdict: StateFlow<Verdict> =
        _verdict.asStateFlow()

    private val _unsupported =
        MutableStateFlow(false)

    val unsupported: StateFlow<Boolean> =
        _unsupported.asStateFlow()

    @Volatile
    var mayRun = false
        private set

    private var prefs: SharedPreferences? = null

    fun install(context: Context) {

        val manager =
            context.getSystemService(
                ActivityManager::class.java
            )

        val memory =
            ActivityManager.MemoryInfo()

        manager?.getMemoryInfo(memory)

        val cores =
            Runtime.getRuntime().availableProcessors()

        mayRun = manager != null &&
            !manager.isLowRamDevice &&
            memory.totalMem >= MIN_MEMORY_BYTES &&
            cores >= MIN_CORES &&
            Build.SUPPORTED_64_BIT_ABIS.isNotEmpty()

        val stored = context.getSharedPreferences(
            PREFS,
            Context.MODE_PRIVATE
        ).also {
            prefs = it
        }

        val timedHere =
            stored.getInt(KEY_VERSION, -1) ==
                BuildConfig.VERSION_CODE &&
            stored.getString(KEY_MODEL, null) ==
                AutomixModels.STEMS.fileName

        _verdict.value = if (timedHere) {

            Verdict.entries.getOrNull(
                stored.getInt(KEY_VERDICT, 0)
            ) ?: Verdict.Unknown

        } else {

            Verdict.Unknown

        }

        _unsupported.value =
            !mayRun || _verdict.value == Verdict.TooSlow

        Log.i(
            TAG,
            "RAM=${memory.totalMem / 1_000_000} MB, " +
                "Available=${memory.availMem / 1_000_000} MB, " +
                "Cores=$cores, " +
                "Allowed=$mayRun, " +
                "Verdict=${_verdict.value}"
        )
    }

    @Synchronized
    fun record(
        audioSeconds: Double,
        millis: Long
    ): Verdict {

        if (_verdict.value != Verdict.Unknown) {
            return _verdict.value
        }

        val speed =
            audioSeconds * 1000.0 /
                millis.coerceAtLeast(1)

        val result = if (speed >= MIN_SPEED) {
            Verdict.Capable
        } else {
            Verdict.TooSlow
        }

        Log.i(
            TAG,
            "Audio=${audioSeconds}s, " +
                "Time=${millis}ms, " +
                "Speed=${"%.2f".format(speed)}x, " +
                "Verdict=$result"
        )

        _verdict.value = result

        _unsupported.value =
            !mayRun || result == Verdict.TooSlow

        prefs?.edit()
            ?.putInt(KEY_VERDICT, result.ordinal)
            ?.putInt(
                KEY_VERSION,
                BuildConfig.VERSION_CODE
            )
            ?.putString(
                KEY_MODEL,
                AutomixModels.STEMS.fileName
            )
            ?.apply()

        return result
    }

    private const val TAG = "KaraokeDevice"

    private const val PREFS =
        "karaoke_device_adaptive_v2"

    private const val KEY_VERDICT = "verdict"
    private const val KEY_VERSION = "version"
    private const val KEY_MODEL = "model"

    private const val MIN_MEMORY_BYTES =
        5_000_000_000L

    private const val MIN_CORES = 8

    private const val MIN_SPEED = 1.0
}
