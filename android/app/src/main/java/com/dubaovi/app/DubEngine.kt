package com.dubaovi.app

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.math.roundToInt

/**
 * Motor de dublagem do Dubaovi.
 *
 * Dois modos:
 *  1) SERVIDOR (padrão, rápido): envia o vídeo ao motor Python (Whisper +
 *     Chatterbox com clonagem real de voz) e recebe o MP4 dublado pronto.
 *  2) NO APARELHO: usa o TextToSpeech pt-BR do sistema (synthesizeToFile),
 *     aplica o tom clonado (pitch) de cada falante, sincroniza cada fala na
 *     janela original e grava o MP4 com MediaMuxer.
 */
class DubEngine(private val ctx: Context) {

    private val http = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.MINUTES)
        .writeTimeout(10, TimeUnit.MINUTES)
        .build()

    // ------------------------------------------------------------------
    // 1) MODO SERVIDOR
    // ------------------------------------------------------------------
    suspend fun dubViaBackend(
        video: File,
        settings: DubSettings,
        onStage: (String, Int) -> Unit
    ): DubResult = withContext(Dispatchers.IO) {
        val base = settings.backendUrl.trimEnd('/')
        onStage("Enviando vídeo para o motor…", 5)

        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("file", video.name, video.asRequestBody("video/*".toMediaTypeOrNull()))
            .addFormDataPart("clone", settings.cloneVoice.toString())
            .addFormDataPart("continuity", settings.voiceContinuity.toString())
            .addFormDataPart("original_audio", settings.originalAudio.name.lowercase())
            .addFormDataPart("speed", settings.speed.toString())
            .build()

        val req = Request.Builder().url("$base/dub").post(body).build()
        val resp = http.newCall(req).execute()
        if (!resp.isSuccessful) throw RuntimeException("Servidor respondeu ${resp.code}")
        val jobId = JSONObject(resp.body!!.string()).getString("job_id")
        resp.close()

        // polling de progresso
        var segments: List<Segment> = emptyList()
        while (true) {
            val sResp = http.newCall(Request.Builder().url("$base/status/$jobId").get().build()).execute()
            val sJson = JSONObject(sResp.body!!.string()); sResp.close()
            val status = sJson.optString("status")
            onStage(sJson.optString("stage", "Processando…"), sJson.optInt("progress", 0))
            if (status == "done") {
                segments = parseSegments(sJson.optJSONArray("segments"))
                break
            }
            if (status == "error") throw RuntimeException(sJson.optString("error", "Erro no servidor"))
            kotlinx.coroutines.delay(1200)
        }

        onStage("Baixando vídeo dublado…", 98)
        val rResp = http.newCall(Request.Builder().url("$base/result/$jobId").get().build()).execute()
        if (!rResp.isSuccessful) throw RuntimeException("Falha ao baixar resultado (${rResp.code})")
        val out = File(ctx.cacheDir, "dubaovi-dublado.mp4")
        out.writeBytes(rResp.body!!.bytes()); rResp.close()
        onStage("Pronto!", 100)
        DubResult(out.absolutePath, segments, viaBackend = true)
    }

    private fun parseSegments(arr: JSONArray?): List<Segment> {
        if (arr == null) return emptyList()
        return List(arr.length()) { i ->
            val o = arr.getJSONObject(i)
            Segment(
                id = i,
                start = o.optDouble("start"),
                end = o.optDouble("end"),
                original = o.optString("original"),
                pt = o.optString("pt"),
                speaker = o.optInt("speaker", 0),
                f0 = o.optDouble("f0", 150.0)
            )
        }
    }

    // ------------------------------------------------------------------
    // 2) MODO NO APARELHO (TTS do sistema + sincronização + mux)
    // ------------------------------------------------------------------
    private var tts: TextToSpeech? = null

    private suspend fun ensureTts(): TextToSpeech = suspendCancellableCoroutine { cont ->
        if (tts != null) { cont.resume(tts!!); return@suspendCancellableCoroutine }
        lateinit var t: TextToSpeech
        t = TextToSpeech(ctx) { status ->
            if (status == TextToSpeech.SUCCESS) {
                t.language = Locale("pt", "BR")
                tts = t; cont.resume(t)
            } else cont.resumeWith(Result.failure(RuntimeException("TTS indisponível")))
        }
        tts = t
    }

    /** Sintetiza um texto em WAV (voz pt-BR com tom clonado). */
    private suspend fun synthWav(text: String, pitch: Float, rate: Float, out: File) {
        val t = ensureTts()
        t.setPitch(pitch); t.setSpeechRate(rate)
        suspendCancellableCoroutine<Unit> { cont ->
            val id = UUID.randomUUID().toString()
            t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(u: String?) {}
                override fun onDone(u: String?) { if (u == id) cont.resume(Unit) }
                override fun onError(u: String?) { cont.resumeWith(Result.failure(RuntimeException("TTS falhou"))) }
            })
            val params = android.os.Bundle().apply { putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, id) }
            t.synthesizeToFile(text, params, out, id)
        }
    }

    /**
     * Dublagem completa no aparelho a partir de um roteiro (segmentos com
     * janelas de tempo). Cada fala é sintetizada, encaixada na janela
     * original (acelera até 1.35x se passar) e mixada numa trilha única.
     */
    suspend fun dubOnDevice(
        video: File,
        segments: List<Segment>,
        settings: DubSettings,
        onStage: (String, Int) -> Unit
    ): DubResult = withContext(Dispatchers.IO) {
        val duration = probeDuration(video)
        val work = File(ctx.cacheDir, "dubwork").apply { mkdirs() }

        onStage("Gerando vozes em pt-BR…", 30)
        segments.forEachIndexed { idx, s ->
            val wav = File(work, "seg${s.id}.wav")
            val pitch = if (settings.cloneVoice) VoiceProfile.ttsPitch(s.f0) else 1f
            synthWav(s.pt, pitch, VoiceProfile.ttsRate(settings.speed), wav)
            s.ttsWav = wav.absolutePath; s.status = "voz pronta"
            onStage("Dublando… ${idx + 1}/${segments.size}", 30 + (idx + 1) * 45 / segments.size)
        }

        onStage("Sincronizando com o vídeo…", 80)
        val dubbedWav = File(work, "trilha.wav")
        buildTimelineWav(segments, duration, dubbedWav)

        onStage("Gravando vídeo dublado…", 90)
        val out = File(ctx.cacheDir, "dubaovi-dublado.mp4")
        muxVideo(video, dubbedWav, out, settings.originalAudio == OriginalAudio.KEEP_QUIET)
        onStage("Pronto!", 100)
        DubResult(out.absolutePath, segments, viaBackend = false)
    }

    /** Monta a trilha única: cada fala no seu horário, silêncio preservado. */
    private fun buildTimelineWav(segments: List<Segment>, durationSec: Double, out: File) {
        val sr = 44100
        val total = (durationSec * sr).toInt()
        val mix = FloatArray(total)
        segments.forEach { s ->
            val wav = s.ttsWav?.let { File(it) } ?: return@forEach
            val (pcm, wavSr) = readWav(wav)
            val window = (s.end - s.start).coerceAtLeast(0.3)
            val ttsDur = pcm.size.toDouble() / wavSr
            val rate = if (ttsDur > window) minOf(1.35, ttsDur / window) else 1.0
            val off = (s.start * sr).toInt()
            var i = 0
            while (true) {
                val srcIdx = (i * rate).toInt()
                if (srcIdx >= pcm.size || off + i >= total) break
                // interpola p/ 44.1k
                val pos = srcIdx.toDouble() * wavSr / sr
                val p0 = pos.toInt(); val frac = (pos - p0).toFloat()
                val a = pcm.getOrElse(p0) { 0f }; val b = pcm.getOrElse(p0 + 1) { 0f }
                mix[off + i] += (a + (b - a) * frac) * 0.95f
                i++
            }
        }
        writeWav(out, mix, sr)
    }

    // ------------------------------------------------------------------
    // Utilidades de áudio/vídeo
    // ------------------------------------------------------------------
    fun probeDuration(f: File): Double {
        val ex = MediaExtractor().apply { setDataSource(f.absolutePath) }
        var dur = 0L
        for (i in 0 until ex.trackCount) {
            val fmt = ex.getTrackFormat(i)
            if (fmt.containsKey(MediaFormat.KEY_DURATION)) {
                dur = maxOf(dur, fmt.getLong(MediaFormat.KEY_DURATION))
            }
        }
        ex.release()
        return dur / 1_000_000.0
    }

    /** Decodifica o áudio do vídeo p/ PCM mono 16kHz (p/ análise de tom). */
    fun decodePcm16k(video: File): Pair<ShortArray, Int> {
        val sr = 16000
        val ex = MediaExtractor().apply { setDataSource(video.absolutePath) }
        var track = -1; var decoder: MediaCodec? = null; var inSr = 44100; var inCh = 1
        for (i in 0 until ex.trackCount) {
            val fmt = ex.getTrackFormat(i)
            val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith("audio/")) {
                track = i
                inSr = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                inCh = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                decoder = MediaCodec.createDecoderByType(mime).apply { configure(fmt, null, null, 0); start() }
                break
            }
        }
        require(decoder != null && track >= 0) { "Sem trilha de áudio" }
        ex.selectTrack(track)
        val bytes = mutableListOf<Byte>()
        val info = MediaCodec.BufferInfo()
        var eof = false
        while (!eof) {
            val inIdx = decoder.dequeueInputBuffer(10_000)
            if (inIdx >= 0) {
                val buf = decoder.getInputBuffer(inIdx)!!
                val size = ex.readSampleData(buf, 0)
                if (size < 0) decoder.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                else { decoder.queueInputBuffer(inIdx, 0, size, ex.sampleTime, 0); ex.advance() }
            }
            val outIdx = decoder.dequeueOutputBuffer(info, 10_000)
            if (outIdx >= 0) {
                val outBuf = decoder.getOutputBuffer(outIdx)!!
                val arr = ByteArray(info.size); outBuf.get(arr)
                bytes.addAll(arr.toList())
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) eof = true
                decoder.releaseOutputBuffer(outIdx, false)
            } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val f = decoder.outputFormat
                inSr = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                inCh = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            }
        }
        decoder.stop(); decoder.release(); ex.release()

        // bytes PCM16 → mono 16k
        val n = bytes.size / 2
        val mono = FloatArray(n / inCh)
        for (i in mono.indices) {
            var acc = 0f
            for (c in 0 until inCh) {
                val idx = (i * inCh + c) * 2
                if (idx + 1 < bytes.size) {
                    val v = (bytes[idx].toInt() and 0xFF) or (bytes[idx + 1].toInt() shl 8)
                    acc += (if (v > 32767) v - 65536 else v) / 32768f
                }
            }
            mono[i] = acc / inCh
        }
        val out = ShortArray((mono.size.toDouble() * sr / inSr).toInt())
        for (i in out.indices) {
            val pos = i.toDouble() * inSr / sr
            val p0 = pos.toInt(); val frac = (pos - p0).toFloat()
            val a = mono.getOrElse(p0) { 0f }; val b = mono.getOrElse(p0 + 1) { 0f }
            out[i] = ((a + (b - a) * frac) * 32767).roundToInt().toShort()
        }
        return out to sr
    }

    /** Copia o vídeo (sem re-encode) e grava a trilha dublado em AAC. */
    private fun muxVideo(video: File, dubbedWav: File, out: File, keepOriginal: Boolean) {
        val muxer = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        val ex = MediaExtractor().apply { setDataSource(video.absolutePath) }
        var vTrack = -1
        for (i in 0 until ex.trackCount) {
            val mime = ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith("video/")) { vTrack = i; break }
        }
        require(vTrack >= 0) { "Sem trilha de vídeo" }
        ex.selectTrack(vTrack)
        val vMux = muxer.addTrack(ex.getTrackFormat(vTrack))

        val sr = 44100
        val aFmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sr, 1)
        aFmt.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
        aFmt.setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            .apply { configure(aFmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE); start() }
        val aMux = muxer.addTrack(aFmt)
        muxer.start()

        // 1) vídeo: cópia direta dos pacotes (qualidade intacta)
        val info = MediaCodec.BufferInfo()
        val buf = java.nio.ByteBuffer.allocate(1024 * 1024)
        while (true) {
            val size = ex.readSampleData(buf, 0)
            if (size < 0) break
            info.set(0, size, ex.sampleTime, 0)
            muxer.writeSampleData(vMux, buf, info)
            ex.advance()
        }
        ex.release()

        // 2) áudio dublado → AAC
        val (pcm, wavSr) = readWav(dubbedWav)
        val original = if (keepOriginal) runCatching { decodePcm16k(video).first }.getOrNull() else null
        val pcm44 = FloatArray((pcm.size.toDouble() * sr / wavSr).toInt())
        for (i in pcm44.indices) {
            val pos = i.toDouble() * wavSr / sr
            val p0 = pos.toInt(); val frac = (pos - p0).toFloat()
            val a = pcm.getOrElse(p0) { 0f }; val b = pcm.getOrElse(p0 + 1) { 0f }
            var v = a + (b - a) * frac
            if (original != null) { // original por baixo (15%)
                val oi = (i.toDouble() * sr / 16000).toInt()
                v += original.getOrElse(oi) { 0 }.toFloat() / 32768f * 0.15f
            }
            pcm44[i] = v.coerceIn(-1f, 1f)
        }
        var fed = 0; var drained = false
        val chunk = 4096
        while (!drained) {
            val inIdx = encoder.dequeueInputBuffer(10_000)
            if (inIdx >= 0) {
                val inBuf = encoder.getInputBuffer(inIdx)!!
                val remaining = pcm44.size - fed
                if (remaining <= 0) {
                    encoder.queueInputBuffer(inIdx, 0, 0, fed.toLong() * 1_000_000 / sr, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                } else {
                    val n = minOf(chunk, remaining)
                    for (k in 0 until n) {
                        val v = (pcm44[fed + k] * 32767).roundToInt().toShort()
                        inBuf.putShort(v)
                    }
                    encoder.queueInputBuffer(inIdx, 0, n * 2, fed.toLong() * 1_000_000 / sr, 0)
                    fed += n
                }
            }
            val outIdx = encoder.dequeueOutputBuffer(info, 10_000)
            if (outIdx >= 0) {
                val outBuf = encoder.getOutputBuffer(outIdx)!!
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) drained = true
                if (info.size > 0) muxer.writeSampleData(aMux, outBuf, info)
                encoder.releaseOutputBuffer(outIdx, false)
            }
        }
        encoder.stop(); encoder.release(); muxer.stop(); muxer.release()
    }

    // ------------------------------------------------------------------
    // WAV (PCM16)
    // ------------------------------------------------------------------
    fun readWav(f: File): Pair<FloatArray, Int> {
        val b = f.readBytes()
        var sr = 44100; var dataOff = 44; var i = 12
        while (i + 8 <= b.size) {
            val id = String(b, i, 4, Charsets.US_ASCII)
            val size = (b[i + 4].toInt() and 0xFF) or ((b[i + 5].toInt() and 0xFF) shl 8) or
                ((b[i + 6].toInt() and 0xFF) shl 16) or ((b[i + 7].toInt() and 0xFF) shl 24)
            if (id == "fmt ") sr = (b[i + 12].toInt() and 0xFF) or ((b[i + 13].toInt() and 0xFF) shl 8) or
                ((b[i + 14].toInt() and 0xFF) shl 16) or ((b[i + 15].toInt() and 0xFF) shl 24)
            if (id == "data") { dataOff = i + 8; break }
            i += 8 + size
        }
        val n = (b.size - dataOff) / 2
        val out = FloatArray(n)
        for (k in 0 until n) {
            val idx = dataOff + k * 2
            val v = (b[idx].toInt() and 0xFF) or (b[idx + 1].toInt() shl 8)
            out[k] = (if (v > 32767) v - 65536 else v) / 32768f
        }
        return out to sr
    }

    private fun writeWav(f: File, pcm: FloatArray, sr: Int) {
        val n = pcm.size
        val header = ByteArray(44)
        fun ws(off: Int, s: String) { for (k in s.indices) header[off + k] = s[k].code.toByte() }
        fun u32(off: Int, v: Int) { for (k in 0..3) header[off + k] = (v shr (8 * k)).toByte() }
        fun u16(off: Int, v: Int) { header[off] = v.toByte(); header[off + 1] = (v shr 8).toByte() }
        ws(0, "RIFF"); u32(4, 36 + n * 2); ws(8, "WAVE"); ws(12, "fmt ")
        u32(16, 16); u16(20, 1); u16(22, 1); u32(24, sr); u32(28, sr * 2); u16(32, 2); u16(34, 16)
        ws(36, "data"); u32(40, n * 2)
        val body = ByteArray(n * 2)
        for (k in 0 until n) {
            val v = (pcm[k].coerceIn(-1f, 1f) * 32767).roundToInt().toShort()
            body[k * 2] = v.toByte(); body[k * 2 + 1] = (v.toInt() shr 8).toByte()
        }
        f.writeBytes(header + body)
    }
}
