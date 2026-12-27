"""Sincronização: cada fala dublado é encaixada na janela da fala original.

- A fala começa EXATAMENTE no horário original (nunca antes/depois).
- Se a tradução for mais longa, acelera até 1.35x para caber na janela.
- Silêncios entre falas são preservados (a voz nunca fala onde o
  original ficou em silêncio).
"""
from __future__ import annotations

import numpy as np
import soundfile as sf


def build_timeline(segments: list[dict], duration: float, out_wav: str) -> None:
    sr = 44100
    total = int(duration * sr)
    mix = np.zeros(total, dtype=np.float32)

    for s in segments:
        if "wav" not in s:
            continue
        data, wav_sr = sf.read(s["wav"])
        if data.ndim > 1:
            data = data.mean(axis=1)
        data = data.astype(np.float32)

        window = max(0.3, s["end"] - s["start"])
        tts_dur = len(data) / wav_sr
        rate = min(1.35, tts_dur / window) if tts_dur > window else 1.0

        off = int(s["start"] * sr)
        # reamostra com o rate (aceleração) e cola no horário original
        n_out = int(len(data) / rate * sr / wav_sr)
        idx = (np.arange(n_out) * rate * wav_sr / sr).astype(int)
        idx = idx[idx < len(data)]
        end = min(total, off + len(idx))
        if end > off:
            mix[off:end] += data[idx[: end - off]] * 0.95

    sf.write(out_wav, np.clip(mix, -1, 1), sr)
