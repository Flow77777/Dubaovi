package com.dubaovi.app

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Perfil de voz: extrai o tom (F0) de cada fala por autocorrelação e agrupa
 * falantes. É a base da "clonagem de tom" e da "continuação de voz":
 * com continuação ativa, todos os segmentos compartilham o MESMO perfil —
 * a voz nunca muda no meio do vídeo.
 */
object VoiceProfile {

    /** F0 mediano (Hz) do trecho [startSec, endSec] do PCM 16kHz mono. */
    fun pitchOf(pcm: ShortArray, sampleRate: Int, startSec: Double, endSec: Double): Double {
        val s0 = (startSec * sampleRate).toInt().coerceIn(0, pcm.size - 1)
        val s1 = (endSec * sampleRate).toInt().coerceIn(s0 + 1, pcm.size)
        val win = (sampleRate * 0.04).toInt() // 40ms
        val f0s = mutableListOf<Double>()
        var i = s0
        while (i + win < s1) {
            var rms = 0.0
            for (j in i until i + win) { val v = pcm[j] / 32768.0; rms += v * v }
            if (sqrt(rms / win) > 0.02) {
                val minP = sampleRate / 400
                val maxP = sampleRate / 70
                var best = 0; var bestV = -1.0
                for (p in minP until maxP) {
                    var c = 0.0
                    var j = 0
                    while (j < win - p) { c += pcm[i + j] * pcm[i + j + p]; j += 2 }
                    if (c > bestV) { bestV = c; best = p }
                }
                if (best > 0) f0s.add(sampleRate.toDouble() / best)
            }
            i += win
        }
        if (f0s.isEmpty()) return 150.0
        f0s.sort()
        return f0s[f0s.size / 2]
    }

    /**
     * Atribui speaker a cada segmento.
     * - Continuação ON  → speaker 0 para todos (voz única, não muda).
     * - Continuação OFF → agrupa por tom: grave / médio / agudo (até 3 vozes).
     */
    fun assignSpeakers(segments: List<Segment>, continuity: Boolean, clone: Boolean) {
        segments.forEach { s ->
            s.speaker = when {
                continuity || !clone -> 0
                s.f0 < 140 -> 0
                s.f0 < 190 -> 1
                else -> 2
            }
        }
    }

    /** Pitch/rate do TextToSpeech a partir do F0 clonado (modo no aparelho). */
    fun ttsPitch(f0: Double): Float = (f0 / 150.0).toFloat().coerceIn(0.7f, 1.4f)
    fun ttsRate(baseSpeed: Float): Float = baseSpeed.coerceIn(0.8f, 1.3f)

    /** Nome amigável da voz do falante. */
    fun voiceName(speaker: Int, continuity: Boolean): String =
        if (continuity) "Voz principal" else "Voz ${speaker + 1}"
}
