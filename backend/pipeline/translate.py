"""Tradução para Português (Brasil) — MyMemory (sem chave), com cache e fallback."""
from __future__ import annotations

import asyncio
import httpx

_cache: dict[str, str] = {}


async def _one(client: httpx.AsyncClient, text: str, src: str) -> str:
    if src.startswith("pt") or not text.strip():
        return text
    key = f"{src}|{text}"
    if key in _cache:
        return _cache[key]
    try:
        r = await client.get(
            "https://api.mymemory.translated.net/get",
            params={"q": text, "langpair": f"{src}|pt-br"},
            timeout=15,
        )
        t = r.json().get("responseData", {}).get("translatedText", "")
        if t and "INVALID" not in t and "MYMEMORY WARNING" not in t:
            _cache[key] = t
            return t
    except Exception:
        pass
    return text  # fallback: mantém original


async def translate_all(segments: list[dict], src_lang: str) -> None:
    """Preenche s['pt'] em cada segmento (paralelo, 6 por vez)."""
    sem = asyncio.Semaphore(6)
    async with httpx.AsyncClient() as client:
        async def job(s: dict) -> None:
            async with sem:
                s["pt"] = await _one(client, s["text"], src_lang)

        await asyncio.gather(*(job(s) for s in segments))
