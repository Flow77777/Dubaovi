package com.dubaovi.app

/** Uma fala do vídeo: janela original + tradução em pt-BR + voz. */
data class Segment(
    val id: Int,
    val start: Double,          // segundos — início exato da fala original
    val end: Double,            // segundos — fim exato da fala original
    val original: String,       // texto original (idioma do vídeo)
    var pt: String,             // tradução em Português (Brasil) — editável
    var speaker: Int = 0,       // id do falante (0,1,2…)
    var f0: Double = 150.0,     // tom fundamental médio (Hz) — base da clonagem
    var ttsWav: String? = null, // caminho do WAV sintetizado (modo no aparelho)
    var status: String = "pendente"
)

enum class OriginalAudio { REMOVE, KEEP_QUIET }

data class DubSettings(
    var cloneVoice: Boolean = true,       // clonar o tom da voz original
    var voiceContinuity: Boolean = true,  // "continuação": mesma voz em todas as falas
    var originalAudio: OriginalAudio = OriginalAudio.REMOVE,
    var speed: Float = 1f,                // 1f normal · 1.15f rápido
    var backendUrl: String = "http://10.0.2.2:8000" // emulador; troque p/ seu servidor
)

data class DubResult(
    val dubbedVideoPath: String,
    val segments: List<Segment>,
    val viaBackend: Boolean
)
