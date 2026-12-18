"""Поиск ссылок на YouTube в тексте сообщения."""

from __future__ import annotations

import re
from urllib.parse import parse_qs, urlparse

_URL_RE = re.compile(r"https?://[^\s<>\"']+", re.IGNORECASE)

_HOSTS = {
    "youtube.com", "www.youtube.com", "m.youtube.com",
    "music.youtube.com", "youtu.be", "www.youtu.be",
}

_ID_RE = re.compile(r"^[\w-]{11}$")


def video_id(url: str) -> str | None:
    """Достаёт id ролика из любой формы ссылки YouTube."""
    try:
        parsed = urlparse(url)
    except ValueError:
        return None

    host = (parsed.hostname or "").lower()
    if host not in _HOSTS:
        return None

    # Короткая форма youtu.be/<id> — её отдаёт кнопка «Поделиться».
    if host.endswith("youtu.be"):
        candidate = parsed.path.lstrip("/").split("/")[0]
        return candidate if _ID_RE.match(candidate) else None

    if parsed.path == "/watch":
        candidate = parse_qs(parsed.query).get("v", [""])[0]
        return candidate if _ID_RE.match(candidate) else None

    # /shorts/<id>, /live/<id>, /embed/<id>
    parts = [p for p in parsed.path.split("/") if p]
    if len(parts) >= 2 and parts[0] in {"shorts", "live", "embed", "v"}:
        return parts[1] if _ID_RE.match(parts[1]) else None

    return None


def canonical(vid: str) -> str:
    return f"https://www.youtube.com/watch?v={vid}"


def extract(text: str) -> list[tuple[str, str]]:
    """Все ролики из текста: пары (video_id, канонический url), без повторов."""
    found: list[tuple[str, str]] = []
    seen: set[str] = set()
    for raw in _URL_RE.findall(text or ""):
        # Хвостовая пунктуация прилипает к ссылке при копировании.
        raw = raw.rstrip(".,;:!?)»\"'")
        vid = video_id(raw)
        if vid and vid not in seen:
            seen.add(vid)
            found.append((vid, canonical(vid)))
    return found
