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

# Строгие формы для данных, пришедших по API: только ASCII, как у YouTube.
# Проверяются через fullmatch: «$» в Python пропускает перевод строки в конце.
_STRICT_ID_RE = re.compile(r"[A-Za-z0-9_-]{11}")
_CHANNEL_ID_RE = re.compile(r"UC[A-Za-z0-9_-]{22}")
_CHANNEL_URL_RE = re.compile(
    r"youtube\.com/channel/(UC[A-Za-z0-9_-]{22})(?![A-Za-z0-9_-])"
)


def is_video_id(text: str) -> bool:
    return bool(_STRICT_ID_RE.fullmatch(text or ""))


def is_channel_id(text: str) -> bool:
    return bool(_CHANNEL_ID_RE.fullmatch(text or ""))


def channel_id(text: str) -> str | None:
    """id канала из «UC…» или из ссылки youtube.com/channel/UC….

    Ссылки вида youtube.com/@имя сюда не подходят: чтобы узнать по ним id,
    нужно открыть страницу канала, а её YouTube серверу в дата-центре не
    отдаёт. Такие ссылки разбирает телефон и присылает уже id.
    """
    text = (text or "").strip()
    if is_channel_id(text):
        return text
    found = _CHANNEL_URL_RE.search(text)
    return found.group(1) if found else None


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


def strip_video_links(text: str) -> str:
    """Текст без ссылок на ролики — заметка из Telegram хранится целым
    сообщением, вместе со ссылкой, а править её хочется без ссылки."""
    def drop(match: re.Match) -> str:
        return "" if video_id(match.group(0).rstrip(".,;:!?)»\"'")) else match.group(0)

    stripped = _URL_RE.sub(drop, text or "")
    return "\n".join(line.strip() for line in stripped.splitlines()).strip()


def find_video_id(text: str) -> str | None:
    """id ролика из того, что вставили в поиск: ссылка любой формы, в том
    числе без https://, или сам id."""
    text = (text or "").strip()
    if is_video_id(text):
        return text
    found = extract(text if "://" in text else "https://" + text)
    return found[0][0] if found else None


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
