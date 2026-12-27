"""Transcrição com faster-whisper (CTranslate2 int8 — rápido) e timestamps por fala."""
from __future__ import annotations

import os
import subprocess
import tempfile

_MODEL = None


def _model():
    global _MODEL
    if _MODEL is None:
        from faster_whisper import WhisperModel

        name = os.getenv("WHISPER_MODEL", "large-v3-turbo")
        _MODEL = WhisperModel(name, device="cpu", compute_type="int8")
    return _MODEL


def _extract_wav_16k(video_path: str) -> str:
    """Extrai o áudio em WAV 16kHz mono (entrada ideal do Whisper)."""
    fd, wav = tempfile.mkstemp(suffix=".wav")
    os.close(fd)
    subprocess.run(
        ["ffmpeg", "-y", "-v", "error", "-i", video_path,
         "-ac", "1", "-ar", "16000", "-c:a", "pcm_s16le", wav],
        check=True,
    )
    return wav


def transcribe(video_path: str) -> tuple[list[dict], str]:
    """Retorna (segmentos [{start,end,text}], idioma_detectado)."""
    wav = _extract_wav_16k(video_path)
    try:
        segments, info = _model().transcribe(
            wav,
            vad_filter=True,                 # remove silêncio → falas limpas
            vad_parameters={"min_silence_duration_ms": 400},
            word_timestamps=False,
        )
        segs = [
            {"start": float(s.start), "end": float(s.end), "text": s.text.strip()}
            for s in segments
            if s.text.strip() and s.end > s.start
        ]
        return segs, info.language
    finally:
        os.unlink(wav)
