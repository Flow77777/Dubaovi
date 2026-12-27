"""Dubaovi — motor de dublagem (FastAPI).

Contrato (usado pelo app Android):
  POST /dub            (multipart: file, clone, continuity, original_audio, speed) → {job_id}
  GET  /status/{id}    → {status, progress, stage, segments?, error?}
  GET  /result/{id}    → MP4 dublado
  GET  /health         → {ok: true}

Pipeline rápido: Whisper int8 → tradução paralela → Chatterbox (clonagem)
→ sincronização por janela → ffmpeg stream-copy (sem re-encode do vídeo).
"""
from __future__ import annotations

import asyncio
import os
import shutil
import subprocess
import tempfile
import threading
import uuid

from fastapi import FastAPI, File, Form, HTTPException, UploadFile
from fastapi.responses import FileResponse, JSONResponse

from pipeline import mux, sync, synthesize, translate, voices
from pipeline.transcribe import transcribe

app = FastAPI(title="Dubaovi Dubbing Engine")

JOBS: dict[str, dict] = {}
WORK = os.getenv("DUBAOVI_WORK", "/tmp/dubaovi")
os.makedirs(WORK, exist_ok=True)


def _set(job: dict, **kw) -> None:
    job.update(kw)


def _duration(path: str) -> float:
    r = subprocess.run(
        ["ffprobe", "-v", "error", "-show_entries", "format=duration",
         "-of", "default=noprint_wrappers=1:nokey=1", path],
        capture_output=True, text=True,
    )
    try:
        return float(r.stdout.strip())
    except Exception:
        return 0.0


def _run_job(job_id: str, video_path: str, clone: bool, continuity: bool,
             keep_original: bool, speed: float) -> None:
    job = JOBS[job_id]
    try:
        _set(job, stage="Transcrevendo áudio (Whisper)…", progress=10)
        segments, lang = transcribe(video_path)
        if not segments:
            raise RuntimeError("Nenhuma fala encontrada no áudio.")

        _set(job, stage="Identificando falantes e tom da voz…", progress=30)
        refs = voices.assign_speakers(video_path, segments, continuity, clone)

        _set(job, stage="Traduzindo para Português (Brasil)…", progress=45)
        asyncio.run(translate.translate_all(segments, lang))

        _set(job, stage="Clonando vozes e dublando (Chatterbox)…", progress=65)
        synthesize.synthesize_all(segments, refs, speed)

        _set(job, stage="Sincronizando com o vídeo…", progress=85)
        dubbed = os.path.join(WORK, f"{job_id}-trilha.wav")
        sync.build_timeline(segments, _duration(video_path), dubbed)

        _set(job, stage="Gravando vídeo dublado…", progress=93)
        out = os.path.join(WORK, f"{job_id}-dublado.mp4")
        mux.mux(video_path, dubbed, out, keep_original)

        pub = [
            {"start": s["start"], "end": s["end"], "original": s["text"],
             "pt": s.get("pt", s["text"]), "speaker": s.get("speaker", 0),
             "f0": round(s.get("f0", 150.0), 1)}
            for s in segments
        ]
        _set(job, status="done", stage="Pronto!", progress=100,
             segments=pub, result=out)
    except Exception as e:  # noqa: BLE001
        _set(job, status="error", stage="Erro", error=str(e))


@app.get("/health")
def health():
    return {"ok": True, "service": "dubaovi-engine"}


@app.post("/dub")
async def dub(file: UploadFile = File(...),
              clone: bool = Form(True),
              continuity: bool = Form(True),
              original_audio: str = Form("remove"),
              speed: float = Form(1.0)):
    job_id = uuid.uuid4().hex[:12]
    ext = os.path.splitext(file.filename or "video.mp4")[1] or ".mp4"
    video_path = os.path.join(WORK, f"{job_id}-input{ext}")
    with open(video_path, "wb") as f:
        shutil.copyfileobj(file.file, f)

    JOBS[job_id] = {"status": "running", "progress": 2,
                    "stage": "Na fila…", "segments": [], "result": None}
    threading.Thread(
        target=_run_job,
        args=(job_id, video_path, clone, continuity,
              original_audio == "keep", speed),
        daemon=True,
    ).start()
    return {"job_id": job_id}


@app.get("/status/{job_id}")
def status(job_id: str):
    job = JOBS.get(job_id)
    if not job:
        raise HTTPException(404, "job não encontrado")
    return JSONResponse(job)


@app.get("/result/{job_id}")
def result(job_id: str):
    job = JOBS.get(job_id)
    if not job or job["status"] != "done" or not job.get("result"):
        raise HTTPException(404, "resultado ainda não pronto")
    return FileResponse(job["result"], media_type="video/mp4",
                        filename="dubaovi-video-dublado.mp4")
