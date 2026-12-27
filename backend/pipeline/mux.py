"""Muxagem final com ffmpeg: vídeo copiado (sem re-encode) + trilha dublado.

- Qualidade do vídeo intacta (stream copy).
- original_audio=remove → só a voz nova.
- original_audio=keep   → original a 15% por baixo (música/efeitos ficam).
"""
from __future__ import annotations

import subprocess


def mux(video_path: str, dubbed_wav: str, out_mp4: str, keep_original: bool) -> None:
    if keep_original:
        # mistura: dublado (100%) + original (15%)
        subprocess.run(
            ["ffmpeg", "-y", "-v", "error",
             "-i", video_path, "-i", dubbed_wav,
             "-filter_complex",
             "[0:a]volume=0.15[orig];[1:a][orig]amix=inputs=2:duration=first:dropout_transition=0[a]",
             "-map", "0:v", "-map", "[a]",
             "-c:v", "copy", "-c:a", "aac", "-b:a", "160k",
             "-shortest", out_mp4],
            check=True,
        )
    else:
        subprocess.run(
            ["ffmpeg", "-y", "-v", "error",
             "-i", video_path, "-i", dubbed_wav,
             "-map", "0:v", "-map", "1:a",
             "-c:v", "copy", "-c:a", "aac", "-b:a", "160k",
             "-shortest", out_mp4],
            check=True,
        )
