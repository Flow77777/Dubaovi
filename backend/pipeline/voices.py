"""Identificação de falantes + perfil de voz (base da clonagem e da continuação).

- Extrai o tom (F0) de cada fala com librosa.
- Agrupa falantes por tom (grave/médio/agudo, até 3).
- Com CONTINUAÇÃO ativa: todos os segmentos usam o MESMO perfil — a voz
  nunca muda no meio do vídeo.
- O áudio de referência de cada falante é o trecho mais limpo dele
  (usado pelo Chatterbox para clonar a voz de verdade).
"""
from __future__ import annotations

import subprocess
import tempfile
import os

import numpy as np


def _audio_mono(video_path: str, sr: int = 16000) -> tuple[np.ndarray, int]:
    import soundfile as sf

    fd, wav = tempfile.mkstemp(suffix=".wav")
    os.close(fd)
    subprocess.run(
        ["ffmpeg", "-y", "-v", "error", "-i", video_path,
         "-ac", "1", "-ar", str(sr), "-c:a", "pcm_s16le", wav],
        check=True,
    )
    data, rate = sf.read(wav)
    os.unlink(wav)
    return data.astype(np.float32), rate


def _f0(y: np.ndarray, sr: int, start: float, end: float) -> float:
    import librosa

    s0, s1 = int(start * sr), int(end * sr)
    seg = y[max(0, s0):max(s1, s0 + 1)]
    if len(seg) < sr // 10:
        return 150.0
    f0, _, _ = librosa.pyin(seg, fmin=70, fmax=400, sr=sr)
    f0 = f0[~np.isnan(f0)]
    return float(np.median(f0)) if len(f0) else 150.0


def assign_speakers(video_path: str, segments: list[dict],
                    continuity: bool, clone: bool) -> dict[int, str]:
    """Preenche s['speaker'] e s['f0']; retorna {speaker: caminho_do_ref.wav}."""
    y, sr = _audio_mono(video_path)
    for s in segments:
        s["f0"] = _f0(y, sr, s["start"], s["end"])
        if continuity or not clone:
            s["speaker"] = 0
        else:
            s["speaker"] = 0 if s["f0"] < 140 else (1 if s["f0"] < 190 else 2)

    # referência de voz: trecho mais longo (mais limpo) de cada falante
    refs: dict[int, str] = {}
    for spk in sorted({s["speaker"] for s in segments}):
        best = max((s for s in segments if s["speaker"] == spk),
                   key=lambda s: s["end"] - s["start"])
        fd, ref = tempfile.mkstemp(suffix=".wav")
        os.close(fd)
        subprocess.run(
            ["ffmpeg", "-y", "-v", "error",
             "-ss", str(best["start"]), "-to", str(best["end"]),
             "-i", video_path, "-ac", "1", "-ar", "24000", ref],
            check=True,
        )
        refs[spk] = ref
    return refs
