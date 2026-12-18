"""Обработка одной ссылки: скачать, разложить, проиндексировать.

Порядок шагов подобран так, чтобы частичный сбой оставлял максимум
полезного. Сначала метаданные и текст (они лёгкие и почти никогда не
падают), потом медиа. Если 500-мегабайтное видео не докачается, транскрипт
и заметка уже лежат на диске.
"""

from __future__ import annotations

import logging
import shutil
from collections.abc import Callable
from dataclasses import dataclass
from pathlib import Path

from . import storage, ytdlp
from .config import Config
from .db import Database

log = logging.getLogger(__name__)


class BufferFull(RuntimeError):
    """Буфер упёрся в лимит — нужен внешний диск."""


@dataclass
class Result:
    video_id: str
    title: str
    channel: str
    folder: Path
    size: int
    profile: str
    transcripts: list[str]
    had_chapters: bool
    already_had: bool


def buffer_usage(cfg: Config) -> tuple[int, int]:
    """Занято в буфере и сколько свободно на разделе."""
    used = storage.dir_size(cfg.storage.buffer)
    free = shutil.disk_usage(_existing_parent(cfg.storage.buffer)).free
    return used, free


def _existing_parent(path: Path) -> Path:
    """Ближайший существующий предок — disk_usage требует живой путь."""
    p = path
    while not p.exists() and p != p.parent:
        p = p.parent
    return p


def check_space(cfg: Config, need: int = 0) -> None:
    used, free = buffer_usage(cfg)
    if free - need < cfg.storage.min_free_bytes:
        raise BufferFull(
            f"На диске осталось {storage.human_bytes(free)} — "
            f"меньше порога {cfg.storage.min_free_gb} ГБ. Скачивание остановлено."
        )
    if used + need > cfg.storage.buffer_limit_bytes:
        raise BufferFull(
            f"Буфер занял {storage.human_bytes(used)} из "
            f"{cfg.storage.buffer_limit_gb} ГБ. Подключи внешний диск "
            f"и перенеси архив."
        )


def process(
    url: str,
    profile: str,
    cfg: Config,
    db: Database,
    *,
    progress: Callable[[dict], None] | None = None,
) -> Result:
    info = ytdlp.probe(url, cfg)
    video_id = info.get("id") or ""

    existing = db.video_exists(video_id) if video_id else None
    already_had = existing is not None and existing["downloaded_at"] is not None

    options = {o.profile: o for o in ytdlp.available_options(info, cfg)}
    need = options[profile].size_bytes if profile in options else 0
    check_space(cfg, need or 0)

    lay = storage.layout_for(info, cfg.storage.buffer)
    lay.path.mkdir(parents=True, exist_ok=True)

    # Лёгкое и надёжное — первым.
    storage.write_info(info, lay.path)
    storage.write_description(info, lay.path)
    had_chapters = storage.write_chapters(info, lay.path) is not None

    subs = ytdlp.download_subtitles(url, lay.path, cfg)
    transcripts = storage.write_transcripts(subs, lay.path)

    for txt in transcripts:
        # «transcript.ru.auto.txt» → дорожка «ru.auto»
        track = txt.name.removeprefix("transcript.").removesuffix(".txt")
        try:
            db.index_transcript(video_id, track, txt.read_text(encoding="utf-8"))
        except Exception as exc:
            log.warning("не удалось проиндексировать транскрипт %s: %s", txt, exc)

    thumb = ytdlp.download_thumbnail(url, lay.path, cfg, filename_stem="cover")
    storage.install_cover(thumb, lay.path)

    # Медиа — последним: самое тяжёлое и самое падучее.
    if cfg.download.profiles.get(profile):
        ytdlp.download_media(
            url, profile, lay.path, cfg, filename_stem=lay.stem, progress=progress
        )

    size = storage.dir_size(lay.path)
    db.upsert_video(info, str(lay.relative), profile, size)

    # Если комментарий к ролику уже приходил, освежим notes.md.
    note = db.get_note(video_id) if video_id else None
    if note:
        storage.write_notes(
            lay.path,
            comment=note["text"] or "",
            tag_list=db.video_tags(video_id),
            url=info.get("webpage_url") or url,
            title=info.get("title") or "",
            updated=note["updated_at"],
        )
        db.mark_note_synced(video_id)

    return Result(
        video_id=video_id,
        title=info.get("title") or "",
        channel=info.get("channel") or info.get("uploader") or "",
        folder=lay.path,
        size=size,
        profile=profile,
        transcripts=[
            t.name.removeprefix("transcript.").removesuffix(".txt")
            for t in transcripts
        ],
        had_chapters=had_chapters,
        already_had=already_had,
    )
