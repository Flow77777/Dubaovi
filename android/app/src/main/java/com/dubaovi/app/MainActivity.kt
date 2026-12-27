package com.dubaovi.app

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

// =====================================================================
// ViewModel
// =====================================================================
class DubViewModel : ViewModel() {
    var videoFile by mutableStateOf<File?>(null)
    var videoName by mutableStateOf("")
    var videoDuration by mutableStateOf(0.0)
    var settings by mutableStateOf(DubSettings())
    var mode by mutableStateOf("server") // "server" | "device"
    var scriptText by mutableStateOf("") // modo aparelho: uma fala por linha
    var stage by mutableStateOf("")
    var progress by mutableStateOf(0)
    var busy by mutableStateOf(false)
    var segments by mutableStateOf<List<Segment>>(emptyList())
    var result by mutableStateOf<DubResult?>(null)
    var error by mutableStateOf<String?>(null)
    var step by mutableStateOf(1)

    fun startDub(engine: DubEngine) {
        val video = videoFile ?: return
        busy = true; error = null; result = null
        viewModelScope.launch {
            try {
                val res = if (mode == "server") {
                    engine.dubViaBackend(video, settings) { s, p -> stage = s; progress = p }
                } else {
                    // modo aparelho: roteiro manual com tempos proporcionais
                    val lines = scriptText.lines().map { it.trim() }.filter { it.isNotEmpty() }
                    require(lines.isNotEmpty()) { "Digite o roteiro (uma fala por linha) no modo aparelho." }
                    val totalChars = lines.sumOf { it.length }.toDouble()
                    var t = 0.0
                    val segs = lines.mapIndexed { i, line ->
                        val dur = videoDuration * line.length / totalChars
                        val s = Segment(i, t, t + dur, line, line)
                        t += dur; s
                    }
                    // clona o tom de cada janela do áudio original
                    val (pcm, sr) = withContext(Dispatchers.IO) { engine.decodePcm16k(video) }
                    segs.forEach { it.f0 = VoiceProfile.pitchOf(pcm, sr, it.start, it.end) }
                    VoiceProfile.assignSpeakers(segs, settings.voiceContinuity, settings.cloneVoice)
                    engine.dubOnDevice(video, segs, settings) { s, p -> stage = s; progress = p }
                }
                result = res; segments = res.segments; step = 3
            } catch (e: Exception) {
                error = e.message ?: "Erro inesperado"
            } finally { busy = false }
        }
    }

    /** Atualiza só a voz de uma fala (modo aparelho). */
    fun refreshVoice(engine: DubEngine, index: Int) {
        val video = videoFile ?: return
        val res = result ?: return
        viewModelScope.launch {
            try {
                val segs = segments.toMutableList()
                val s = segs[index]
                val pitch = if (settings.cloneVoice) VoiceProfile.ttsPitch(s.f0) else 1f
                // re-dubla tudo (rápido: só o TTS da fala editada muda)
                engine.dubOnDevice(video, segs, settings) { st, p -> stage = st; progress = p }
                result = res.copy(segments = segs); segments = segs
            } catch (e: Exception) { error = e.message }
        }
    }
}

// =====================================================================
// Activity + UI
// =====================================================================
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { DubaoviTheme { DubaoviApp() } }
    }
}

@Composable
fun DubaoviTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = darkColorScheme(), content = content)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DubaoviApp(vm: DubViewModel = viewModel()) {
    val ctx = LocalContext.current
    val engine = remember { DubEngine(ctx) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("🎙️ Dubaovi — Dublagem pt-BR") },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface)
            )
        }
    ) { pad ->
        Column(Modifier.padding(pad).padding(16.dp).verticalScroll(rememberScrollState())) {
            StepIndicator(vm.step)
            Spacer(Modifier.height(16.dp))

            when (vm.step) {
                1 -> StepPickVideo(vm)
                2 -> StepDubOptions(vm, engine)
                3 -> StepResult(vm, engine)
            }
        }
    }
}

@Composable
fun StepIndicator(step: Int) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
        listOf("1 · Vídeo", "2 · Dublar", "3 · Baixar").forEachIndexed { i, label ->
            val n = i + 1
            AssistChip(
                onClick = {},
                label = { Text(if (n < step) "✓ $label" else label) },
                enabled = n == step,
                colors = AssistChipDefaults.assistChipColors(
                    disabledLabelColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    labelColor = MaterialTheme.colorScheme.primary
                )
            )
        }
    }
}

@Composable
fun StepPickVideo(vm: DubViewModel) {
    val ctx = LocalContext.current
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        if (uri != null) {
            vm.viewModelScope.launch(Dispatchers.IO) {
                val f = File(ctx.cacheDir, "video-original")
                ctx.contentResolver.openInputStream(uri)?.use { it.copyTo(f.outputStream()) }
                val eng = DubEngine(ctx)
                val dur = eng.probeDuration(f)
                withContext(Dispatchers.Main) {
                    vm.videoFile = f
                    vm.videoName = uri.lastPathSegment?.substringAfterLast('/') ?: "video"
                    vm.videoDuration = dur
                    vm.step = 2
                }
            }
        }
    }
    Text("Adicione o vídeo", style = MaterialTheme.typography.titleLarge)
    Text("MP4, WEBM, MOV, MKV… A dublagem sai em Português (Brasil), com a voz clonada e sincronizada.",
        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    Spacer(Modifier.height(16.dp))
    Button(onClick = { picker.launch("video/*") }, modifier = Modifier.fillMaxWidth()) {
        Text("📹 Escolher vídeo")
    }
    if (vm.videoFile != null) {
        Spacer(Modifier.height(12.dp))
        Text("✓ ${vm.videoName} · ${"%.1f".format(vm.videoDuration)}s",
            style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
fun StepDubOptions(vm: DubViewModel, engine: DubEngine) {
    val s = vm.settings
    Text("Dublar", style = MaterialTheme.typography.titleLarge)
    Text("Cada fala começa exatamente quando a pessoa original falou — silêncios são respeitados.",
        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    Spacer(Modifier.height(12.dp))

    // Modo
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("Motor", Modifier.weight(1f))
        SegmentedButtons(vm.mode, listOf("server" to "Servidor ⚡", "device" to "No aparelho")) { vm.mode = it }
    }
    if (vm.mode == "server") {
        OutlinedTextField(
            value = s.backendUrl, onValueChange = { vm.settings = s.copy(backendUrl = it) },
            label = { Text("URL do motor (backend)") }, modifier = Modifier.fillMaxWidth(),
            singleLine = true
        )
        Text("Padrão do emulador: 10.0.2.2:8000. No celular físico, use o IP do PC/servidor.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    } else {
        OutlinedTextField(
            value = vm.scriptText, onValueChange = { vm.scriptText = it },
            label = { Text("Roteiro (uma fala por linha)") },
            modifier = Modifier.fillMaxWidth().height(140.dp)
        )
    }

    ToggleRow("Clonagem de voz", "Clona o tom (grave/agudo) de quem fala", s.cloneVoice) {
        vm.settings = s.copy(cloneVoice = it)
    }
    ToggleRow("Continuação de voz", "Mantém a MESMA voz em todas as falas — não muda no meio",
        s.voiceContinuity) { vm.settings = s.copy(voiceContinuity = it) }

    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("Áudio original", Modifier.weight(1f))
        SegmentedButtons(
            if (s.originalAudio == OriginalAudio.REMOVE) "remove" else "keep",
            listOf("remove" to "Remover", "keep" to "Manter baixo")
        ) { vm.settings = s.copy(originalAudio = if (it == "remove") OriginalAudio.REMOVE else OriginalAudio.KEEP_QUIET) }
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("Velocidade", Modifier.weight(1f))
        SegmentedButtons(if (s.speed == 1f) "1" else "1.15",
            listOf("1" to "Normal", "1.15" to "Rápido")) { vm.settings = s.copy(speed = it.toFloat()) }
    }

    Spacer(Modifier.height(16.dp))
    Button(onClick = { vm.startDub(engine) }, enabled = !vm.busy, modifier = Modifier.fillMaxWidth()) {
        Text(if (vm.busy) "Dublando…" else "🎙️ Dublar agora")
    }
    if (vm.busy || vm.progress > 0) {
        Spacer(Modifier.height(12.dp))
        LinearProgressIndicator(progress = { vm.progress / 100f }, modifier = Modifier.fillMaxWidth())
        Text(vm.stage, style = MaterialTheme.typography.bodySmall)
    }
    vm.error?.let {
        Spacer(Modifier.height(8.dp))
        Text("⚠️ $it", color = MaterialTheme.colorScheme.error)
    }
}

@Composable
fun StepResult(vm: DubViewModel, engine: DubEngine) {
    val ctx = LocalContext.current
    val res = vm.result
    Text("Vídeo dublado pronto! 🎉", style = MaterialTheme.typography.titleLarge)
    Text(if (res?.viaBackend == true) "Gerado pelo motor com clonagem real de voz."
        else "Gerado no aparelho com voz pt-BR do sistema.",
        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    Spacer(Modifier.height(12.dp))

    if (res != null) {
        val player = remember { ExoPlayer.Builder(ctx).build() }
        DisposableEffect(Unit) { onDispose { player.release() } }
        LaunchedEffect(res) { player.setMediaItem(MediaItem.fromUri(Uri.fromFile(File(res.dubbedVideoPath)))); player.prepare() }
        AndroidView(factory = { c -> PlayerView(c).apply { this.player = player; useController = true } },
            modifier = Modifier.fillMaxWidth().height(220.dp))
        Spacer(Modifier.height(12.dp))
        Button(onClick = {
            saveToDownloads(ctx, File(res.dubbedVideoPath), "dubaovi-video-dublado.mp4")
        }, modifier = Modifier.fillMaxWidth()) { Text("⬇️ Baixar vídeo dublado (MP4)") }
    }

    Spacer(Modifier.height(20.dp))
    Text("Roteiro da dublagem", style = MaterialTheme.typography.titleMedium)
    Text("Edite qualquer fala e toque em “Atualizar voz” — só aquela voz é refeita.",
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    LazyColumn(Modifier.fillMaxWidth().height(420.dp)) {
        items(vm.segments) { seg ->
            SegmentCard(seg, onRefresh = { vm.refreshVoice(engine, seg.id) })
        }
    }
    Spacer(Modifier.height(12.dp))
    OutlinedButton(onClick = { vm.step = 1; vm.result = null }, modifier = Modifier.fillMaxWidth()) {
        Text("Dublar outro vídeo")
    }
}

@Composable
fun SegmentCard(seg: Segment, onRefresh: () -> Unit) {
    Card(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
        Column(Modifier.padding(12.dp)) {
            Row {
                AssistChip(onClick = {}, label = { Text(VoiceProfile.voiceName(seg.speaker, false)) })
                Spacer(Modifier.width(8.dp))
                Text("⏱ ${"%.1f".format(seg.start)}s → ${"%.1f".format(seg.end)}s · 🎵 ${seg.f0.toInt()}Hz",
                    style = MaterialTheme.typography.bodySmall, modifier = Modifier.align(Alignment.CenterVertically))
            }
            Text("“${seg.original}”", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(6.dp))
            var txt by remember(seg.id) { mutableStateOf(seg.pt) }
            OutlinedTextField(value = txt, onValueChange = { txt = it; seg.pt = it },
                modifier = Modifier.fillMaxWidth(), label = { Text("pt-BR") })
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onRefresh) { Text("🔄 Atualizar voz") }
                Text(seg.status, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
fun ToggleRow(title: String, sub: String, value: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title); Text(sub, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = value, onCheckedChange = onChange)
    }
}

@Composable
fun SegmentedButtons(selected: String, options: List<Pair<String, String>>, onPick: (String) -> Unit) {
    Row {
        options.forEach { (key, label) ->
            FilterChip(selected = selected == key, onClick = { onPick(key) }, label = { Text(label) })
            Spacer(Modifier.width(6.dp))
        }
    }
}

fun saveToDownloads(ctx: Context, src: File, name: String) {
    val resolver = ctx.contentResolver
    if (android.os.Build.VERSION.SDK_INT >= 29) {
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, "video/mp4")
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return
        resolver.openOutputStream(uri)?.use { out -> src.inputStream().use { it.copyTo(out) } }
    } else {
        val dest = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), name)
        src.copyTo(dest, overwrite = true)
    }
}
