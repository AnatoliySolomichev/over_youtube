"""Лента на ПК: непросмотренное из ленты качается заранее.

Отдельно от архива: своя папка (по умолчанию ~/YouTube-лента), только сам
ролик в 360p, без транскриптов и заметок. Само ничего не удаляет — ролик
лежит, пока в приложении не решишь: удалить или в архив. Чтобы не забить
системный диск, у папки есть потолок, а качается по одному ролику с паузой:
частые скачивания подряд YouTube принимает за робота.
"""

from __future__ import annotations

import logging
import shutil
from pathlib import Path

from . import links, storage, ytdlp
from .config import Config

log = logging.getLogger(__name__)

# По этим словам в ошибке ясно, что ролик не скачать никогда, — пробовать
# снова незачем. «Sign in to confirm you're not a bot» сюда не входит: это
# временная проверка, после паузы проходит.
_GONE = (
    "private video",
    "video unavailable",
    "this video has been removed",
    "members-only",
    "join this channel",
    "has been terminated",
    "confirm your age",
)


def _existing(path: Path) -> Path:
    while not path.exists() and path != path.parent:
        path = path.parent
    return path


def room(cfg: Config) -> tuple[bool, int, int]:
    """Можно ли качать ещё: (да/нет, занято папкой ленты, свободно на диске).
    Свободное место считается вместе с порогом архива min_free_gb."""
    fc = cfg.feed_cache
    used = storage.dir_size(fc.dir) if fc.dir.exists() else 0
    free = shutil.disk_usage(_existing(fc.dir)).free
    return used < fc.max_bytes and free > cfg.storage.min_free_bytes, used, free


def files_of(root: Path, video_id: str) -> list[Path]:
    """Файлы ролика — по метке [id] в имени. Глоб тут не годится: квадратные
    скобки в нём означают набор символов."""
    if not root.exists():
        return []
    mark = f"[{video_id}]"
    return [p for p in root.rglob("*") if p.is_file() and mark in p.name]


def classify_error(video_id: str, error: Exception | str) -> dict:
    message = str(error)
    gone = any(word in message.lower() for word in _GONE)
    return {
        "video_id": video_id,
        "status": "skipped" if gone else "failed",
        "error": message[:300],
    }


def fetch(item: dict, cfg: Config) -> dict:
    """Скачивает один ролик ленты. Возвращает отчёт для сервера."""
    fc = cfg.feed_cache
    video_id = item["video_id"]
    url = links.canonical(video_id)
    try:
        info = ytdlp.probe(url, cfg)
    except Exception as exc:
        return classify_error(video_id, exc)

    # Трансляция или премьера ещё идёт — качать нечего, зайдём позже.
    live = info.get("live_status")
    if live in ("is_live", "is_upcoming", "post_live"):
        return {"video_id": video_id, "status": "later", "error": live}
    duration = info.get("duration") or 0
    if duration > fc.max_hours * 3600:
        return {"video_id": video_id, "status": "skipped",
                "error": f"длиннее {fc.max_hours:g} ч — смотреть онлайн"}

    lay = storage.layout_for(info, fc.dir)
    try:
        ytdlp.download_media(
            url, fc.profile, fc.dir / lay.channel_dir, cfg,
            filename_stem=f"{lay.stem} [{video_id}]",
        )
    except Exception as exc:
        return classify_error(video_id, exc)

    found = [p for p in files_of(fc.dir, video_id) if not p.name.endswith(".part")]
    if not found:
        return {"video_id": video_id, "status": "failed", "error": "файл не появился"}
    main = max(found, key=lambda p: p.stat().st_size)
    return {
        "video_id": video_id,
        "status": "cached",
        "bytes": sum(p.stat().st_size for p in found),
        "path": str(main.relative_to(fc.dir)),
    }


def remove(video_id: str, cfg: Config) -> int:
    """Стирает файлы ролика из папки ленты — только по решению из
    приложения. Возвращает, сколько места освободилось."""
    root = cfg.feed_cache.dir
    freed = 0
    for path in files_of(root, video_id):
        try:
            size = path.stat().st_size
            path.unlink()
        except FileNotFoundError:
            continue  # уже стёрт — например, вторым удалением подряд
        freed += size
        parent = path.parent
        try:
            if parent != root and parent.is_relative_to(root) and not any(parent.iterdir()):
                parent.rmdir()  # опустевшая папка канала
        except OSError:
            pass  # в папку как раз что-то легло — пусть лежит
    return freed
