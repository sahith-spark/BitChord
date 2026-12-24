package com.music.bitchord.playback.karaoke

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.math.roundToInt

/** Experimental harmonic-evidence adaptive stereo mask, no learned weights. */
class FastVocalCut(private val sampleRate: Int) {
    var level = 1f
    private var applied = 1f
    private var filled = 0
    private var history = false
    private val left = FloatArray(FFT)
    private val right = FloatArray(FFT)
    private val midRe = FloatArray(FFT)
    private val midIm = FloatArray(FFT)
    private val sideRe = FloatArray(FFT)
    private val sideIm = FloatArray(FFT)
    private val sum = FloatArray(FFT)
    private val ready = FloatArray(HOP)
    private val dryL = FloatArray(HOP)
    private val dryR = FloatArray(HOP)
    private val energy = FloatArray(BINS)
    private val previous = FloatArray(BINS)
    private val centered = FloatArray(BINS)
    private val gain = FloatArray(BINS)
    private val band = FloatArray(BINS) { k ->
        val hz = k.toFloat() * sampleRate / FFT
        ((hz - 110f) / 170f).coerceIn(0f, 1f) *
            ((8500f - hz) / 2500f).coerceIn(0f, 1f)
    }
    fun reset() {
        filled = 0; applied = level; history = false
        for (a in arrayOf(left,right,midRe,midIm,sideRe,sideIm,sum,ready,dryL,dryR,energy,previous,centered,gain)) a.fill(0f)
    }
    fun process(samples: FloatArray, frames: Int) {
        for (i in 0 until frames) {
            val p = i * 2
            left[FFT - HOP + filled] = samples[p]
            right[FFT - HOP + filled] = samples[p + 1]
            samples[p] = dryL[filled] - ready[filled]
            samples[p+1] = dryR[filled] - ready[filled]
            if (++filled == HOP) { filled = 0; render() }
        }
    }
    /** Candidate harmonic comb: reward several distinct peaks, not just a loud fundamental. */
    private fun pitch(): Float {
        val step = sampleRate.toFloat() / FFT
        var best = 0f; var bestScore = 0f
        for (hz in 85..380 step 3) {
            var score = 0f; var count = 0
            val fundamental = hz / step
            for (h in 1..10) {
                val k = (fundamental * h).roundToInt()
                if (k < 3 || k+3 >= BINS) continue
                val peak = maxOf(energy[k-1],energy[k],energy[k+1])
                val floor = (energy[k-3] + energy[k+3]) * 0.5f
                val evidence = ((peak-floor)/(peak+1e-9f)).coerceIn(0f,1f)
                if (peak > 0.02f && evidence > 0.35f && centered[k] > 0.55f) {
                    score += evidence * centered[k]; count++
                }
            }
            if (count >= 4 && score > bestScore) { bestScore = score; best = fundamental }
        }
        return best
    }
    private fun render() {
        val target = level.coerceIn(0f,1f)
        applied += (target-applied)*0.5f
        if (abs(target-applied)<0.001f) applied=target
        if (applied < 1f) {
            for (i in 0 until FFT) {
                midRe[i]=(left[i]+right[i])*0.5f*WINDOW[i]
                sideRe[i]=(left[i]-right[i])*0.5f*WINDOW[i]
                midIm[i]=0f; sideIm[i]=0f
            }
            KaraokeFft.transform(midRe,midIm,false)
            KaraokeFft.transform(sideRe,sideIm,false)
            for (k in 0 until BINS) {
                val m=midRe[k]*midRe[k]+midIm[k]*midIm[k]
                val s=sideRe[k]*sideRe[k]+sideIm[k]*sideIm[k]
                energy[k]=sqrt(m)
                centered[k]=((m/(m+s+1e-12f)-0.55f)/0.40f).coerceIn(0f,1f)
            }
            val fundamental=pitch()
            for (k in 0 until BINS) {
                val h=if(fundamental>0f) (k/fundamental).roundToInt() else 0
                val harmonic=if(h in 1..24) (1f-abs(k-h*fundamental)/2.4f).coerceIn(0f,1f) else 0f
                // Sparse isolated tones receive little attenuation; sudden attacks are protected.
                val onset=if(history) ((energy[k]-previous[k])/(energy[k]+previous[k]+1e-9f)).coerceIn(0f,1f) else 0f
                val evidence=(0.16f+0.80f*harmonic)*(1f-0.55f*onset)
                val desired=band[k]*centered[k]*evidence
                gain[k]+=(desired-gain[k])*(if(desired>gain[k]) 0.45f else 0.65f)
                val amount=(1f-applied)*gain[k]
                midRe[k]*=amount; midIm[k]*=amount
                previous[k]=energy[k]
            }
            history=true
            for(k in 1 until FFT/2){ midRe[FFT-k]=midRe[k]; midIm[FFT-k]=-midIm[k] }
            KaraokeFft.transform(midRe,midIm,true)
            for(i in 0 until FFT) sum[i]+=midRe[i]*WINDOW[i]/1.5f
        } else { gain.fill(0f); previous.fill(0f); history=false }
        left.copyInto(dryL,0,0,HOP); right.copyInto(dryR,0,0,HOP)
        sum.copyInto(ready,0,0,HOP); sum.copyInto(sum,0,HOP,FFT); sum.fill(0f,FFT-HOP,FFT)
        left.copyInto(left,0,HOP,FFT); right.copyInto(right,0,HOP,FFT)
    }
    companion object {
        const val FFT=4096
        const val HOP=1024
        const val LATENCY=FFT
        private const val BINS=FFT/2+1
        private val WINDOW=FloatArray(FFT){(0.5-0.5*cos(2*PI*it/FFT)).toFloat()}
    }
}
