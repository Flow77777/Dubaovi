"""Síntese de voz neural com CLONAGEM (Chatterbox) — fallback Kokoro.

Chatterbox clona a voz a partir do áudio de referência do falante.
Com continuação ativa, o MESMO áudio de referência é usado em todas as
falas → a voz não muda no meio do vídeo.
"""
from __future__ import annotations

import os
import tempfile
from concurrent.futures import ThreadPoolExecutor

import soundfile as sf

_MODEL = None


def _model():
    global _MODEL
    if _MODEL is None:
        from chatterbox import ChatterboxTTS

        device = "cuda" if _has_cuda() else "cpu"
        _MODEL = ChatterboxTTS.from_pretrained(device=device)
    return _MODEL


def _has_cuda() -> bool:
    try:
        import torch

        return torch.cuda.is_available()
    except Exception:
        return False


def synthesize_all(segments: list[dict], refs: dict[int, str],
                   speed: float = 1.0) -> None:
    """Gera s['wav'] (caminho) para cada segmento, em paralelo."""
    model = _model()
    sr = model.sr

    def one(s: dict) -> None:
        ref = refs.get(s["speaker"])
        kwargs = {"audio_prompt_path": ref} if ref else {}
        wav = model.generate(s["pt"], **kwargs)
        fd, path = tempfile.mkstemp(suffix=".wav")
        os.close(fd)
        sf.write(path, wav.squeeze().cpu().numpy(), sr)
        s["wav"] = path
        s["wav_sr"] = sr

    with ThreadPoolExecutor(max_workers=4) as ex:
        list(ex.map(one, segments))
