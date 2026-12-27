# 🎙️ Dubaovi — Dublar vídeo em Português (Brasil)

[⬇️ **BAIXAR APK PARA ANDROID**](https://github.com/Flow77777/Dubaovi/releases/download/v1.0.0/dubaovi-v1.0.0.apk)
· [Página de Releases](https://github.com/Flow77777/Dubaovi/releases)

Duble qualquer vídeo em **pt-BR** com **voz clonada**, **natural** e **sincronizada** —
igual ao [Drefly Dub Video](https://tools.drefly.pro/pt/dub-video), mas **sem demora**:
nada de upload lento e fila; o processamento é otimizado (Whisper int8, tradução
paralela, síntese em paralelo e vídeo copiado sem re-encode).

## ✨ Recursos

| Recurso | Como funciona |
|---|---|
| 🇧🇷 **pt-BR** | Transcreve o idioma original, traduz e fala em Português (Brasil) |
| 🎭 **Clonagem de voz** | Clona o tom (grave/agudo) de quem fala — no servidor via Chatterbox; no navegador/app via perfil de tom (F0) |
| 🔁 **Continuação de voz** | Liga/desliga: com **ligada**, a MESMA voz continua em todas as falas (nunca muda no meio); desligada, cada pessoa tem a própria voz |
| ⏱️ **Sincronia perfeita** | Cada fala começa **exatamente** quando a original começou; silêncios são respeitados — a voz nunca fala onde o original calou |
| ✏️ **Roteiro editável** | Edite qualquer linha e toque em *Atualizar voz* — só aquela voz é refeita |
| 🎵 **Áudio original** | *Remover* (só a voz nova) ou *Manter baixo* (música/efeitos a 15% por baixo) |
| 📺 **Qualidade intacta** | O vídeo é copiado sem re-encode — só a trilha de áudio muda |
| 🚫 **Sem marca d'água** | Grátis, sem cadastro, sem limite |

## 📱 Como usar

### Opção 1 — App web (funciona agora, sem instalar)
Abra `web/index.html` no Chrome/Edge (ou sirva com `python3 -m http.server`).
Tudo roda **no seu aparelho**: Whisper (transcrição) + Kokoro-82M (voz neural pt-BR).
A primeira dublagem baixa os modelos de IA (~200 MB); depois é instantâneo.

### Opção 2 — APK Android (recomendado)

📲 **[BAIXAR DUBAOVI-V1.0.0.APK](https://github.com/Flow77777/Dubaovi/releases/download/v1.0.0/dubaovi-v1.0.0.apk)**
(~13 MB, debug, Android 8.0+) — ou veja todos os arquivos em
[Releases](https://github.com/Flow77777/Dubaovi/releases/tag/v1.0.0).

**Instalação:** baixe o arquivo no celular → abra → toque em **Instalar**
(se pedir, autorize "instalar apps desconhecidos" uma vez) → abra o app →
escolha o vídeo → **Dublar agora**.

Cada push no repositório recompila e **atualiza essa mesma release**
(`Actions → Build APK`), então o link acima é sempre a versão mais recente.
Você também pode compilar no Android Studio (instruções abaixo).

No app, escolha o motor:
- **Servidor ⚡** — envia o vídeo ao motor Python (clonagem real de voz). Informe a URL do backend (emulador: `http://10.0.2.2:8000`; celular físico: IP do PC/servidor).
- **No aparelho** — 100% offline: digite o roteiro (uma fala por linha), o app clona o tom de cada janela, sintetiza com a voz pt-BR do sistema e grava o MP4.

### Opção 3 — Motor de dublagem (servidor)
```bash
cd backend
pip install -r requirements.txt   # precisa de ffmpeg instalado
uvicorn main:app --host 0.0.0.0 --port 8000
# ou: docker build -t dubaovi-backend . && docker run -p 8000:8000 dubaovi-backend
```
API: `POST /dub` (multipart) → `GET /status/{id}` → `GET /result/{id}` (MP4).

## 🏗️ Arquitetura

```
web/        App web PWA — Whisper tiny + Kokoro-82M no navegador (rápido, sem upload)
android/    App Kotlin + Compose — cliente do motor + modo 100% no aparelho (TTS + MediaMuxer)
backend/    Motor Python — faster-whisper (int8) + Chatterbox (clonagem) + ffmpeg
.github/    CI que compila o APK a cada push
```

### Por que é mais rápido que o site de referência?
1. **Whisper int8** (CTranslate2) em vez de modelo completo — ~4x mais rápido.
2. **Tradução e síntese em paralelo** (6 traduções e 4 vozes ao mesmo tempo).
3. **Vídeo sem re-encode** (`-c:v copy`) — só a trilha de áudio é nova.
4. **Sem upload no modo web** — o vídeo nunca sai do aparelho.
5. **Modelos em cache** — a primeira vez baixa; depois abre na hora.

## 🔧 Compilar o APK no Android Studio
1. Abra a pasta `android/` no Android Studio.
2. Aguarde o Gradle sincronizar (JDK 17).
3. **Build → Build APK(s)** — o arquivo sai em `app/build/outputs/apk/debug/`.

## 📄 Licenças
Whisper (MIT) · Kokoro-82M (Apache 2.0) · Chatterbox (MIT) · faster-whisper (MIT).
Uso pessoal/educacional. Respeite os direitos autorais dos vídeos que dublar.
