package com.music.bitchord.playback.karaoke

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Fast DSP requires no AI hardware benchmark. Output compatibility is checked by the processor. */
object KaraokeDevice {
    enum class Verdict { Unknown, Capable, TooSlow }
    private val _verdict = MutableStateFlow(Verdict.Unknown)
    val verdict: StateFlow<Verdict> = _verdict.asStateFlow()
    private val _unsupported = MutableStateFlow(false)
    val unsupported: StateFlow<Boolean> = _unsupported.asStateFlow()
    @Volatile var mayRun = false
        private set
    fun install(context: Context) {
        mayRun = true
        _verdict.value = Verdict.Unknown
        _unsupported.value = false
    }
    // Retained for the unused original SCNet worker; Fast DSP never calls this.
    fun record(audioSeconds: Double, millis: Long): Verdict =
        if (audioSeconds * 1000.0 / millis.coerceAtLeast(1) >= 1.0) Verdict.Capable else Verdict.TooSlow
}
