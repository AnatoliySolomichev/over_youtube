"""Архив для приложения без сервера: задания и заметки — с телефона по Wi-Fi.

Приложение может работать без сервера (с 0.8, пока на пробу): тогда «В
архив» и правки заметок копятся на телефоне и приходят сюда, как только
телефон дома, а ПК включён. ПК кладёт задания в свою очередь — ту же таблицу
queue, что у сервера, — качает их между заданиями сервера и рассказывает
телефону, что скачалось, что нет, сколько занято и подключён ли внешний диск.
"""

from __future__ import annotations

import logging
from collections.abc import Callable

from . import backup as backupmod
from . import links, worker
from .config import Config
from .db import Database

log = logging.getLogger(__name__)


def apply_notes(cfg: Config, db: Database, notes: list) -> list[dict]:
    """Правки заметок — в базу и в notes.md: в буфере сразу, на внешнем диске,
    если он подключён, иначе при переносе. Правку старее здешней не записывает.
    Возвращает, что сохранено."""
    saved = []
    for note in notes:
        if not isinstance(note, dict):
            continue
        video_id = str(note.get("video_id") or "")
        if not links.is_video_id(video_id):
            continue
        updated_at = note.get("updated_at")
        known = db.get_note(video_id)
        if known is not None and updated_at and (known["updated_at"] or 0) > updated_at:
            # Телефон, восстановленный из старой копии данных, приносит и старые
            # правки. «Сохранено» — чтобы больше эту не присылал.
            log.info("заметка к %s здесь новее, чем на телефоне, — оставлена", video_id)
            saved.append({"video_id": video_id, "updated_at": updated_at})
            continue
        db.save_note(
            video_id,
            text=str(note.get("text") or ""),
            raw=str(note.get("raw") or ""),
            tag_list=[str(t) for t in note.get("tags") or []],
            updated_at=updated_at,
        )
        try:
            written = backupmod.sync_note(cfg, db, video_id)
        except OSError as exc:
            log.warning("notes.md у %s не переписан: %s", video_id, exc)
            written = False
        log.info("заметка к %s обновлена%s", video_id,
                 "" if written else " — notes.md перепишется позже")
        saved.append({"video_id": video_id, "updated_at": updated_at})
    return saved


class PhoneArchive:
    """Что телефон без сервера делает с архивом на ПК. wake() будит агента:
    пришло задание или «перенести на диск» — не ждать минуту до опроса."""

    def __init__(self, cfg: Config, db: Database, wake: Callable[[], None]):
        self.cfg = cfg
        self.db = db
        self._wake = wake
        self.backup_requested = False
        self.backup_running = False

    def add_tasks(self, tasks: list) -> dict:
        """«В архив» с телефона. Заметка едет вместе с заданием. Уже
        скачанный ролик второй раз не качается — ему достаётся только
        заметка; ждущему ПК меняется качество."""
        accepted = []
        for task in tasks:
            if not isinstance(task, dict):
                continue
            video_id = str(task.get("video_id") or "")
            if not links.is_video_id(video_id):
                continue
            if task.get("note_updated_at") is not None:
                apply_notes(self.cfg, self.db, [{
                    "video_id": video_id,
                    "text": task.get("comment") or "",
                    "raw": task.get("raw") or "",
                    "tags": task.get("tags") or [],
                    "updated_at": task.get("note_updated_at"),
                }])
            profile = str(task.get("profile") or "")
            if profile not in self.cfg.download.profiles:
                profile = self.cfg.download.default_profile
            video = self.db.video_exists(video_id)
            last = self.db.archive_task(video_id)
            if video is not None and video["downloaded_at"]:
                pass                                   # уже в архиве
            elif last is not None and last["status"] in ("pending", "running"):
                if last["status"] == "pending" and last["profile"] != profile:
                    self.db.set_task_profile(last["id"], profile)
            else:
                self.db.enqueue(links.canonical(video_id), profile=profile,
                                video_id=video_id)
                log.info("с телефона в архив: %s (%s)", video_id, profile)
            accepted.append(video_id)
        if accepted:
            self._wake()
        return {"accepted": accepted}

    def save_notes(self, notes: list) -> dict:
        return {"saved": apply_notes(self.cfg, self.db, notes)}

    def status(self) -> dict:
        """Что с архивом: задания с телефона, всё скачанное (и через сервер
        тоже — для поиска по архиву на телефоне) и сам ПК. Считает размер
        буфера — звать не из цикла событий."""
        tasks = [dict(r) for r in self.db.conn.execute(
            "SELECT video_id, profile, status, error, created_at, finished_at, "
            "MAX(id) AS id FROM queue WHERE video_id IS NOT NULL GROUP BY video_id"
        )]
        videos = [dict(r) for r in self.db.conn.execute(
            "SELECT video_id, title, channel, folder, bytes, profile, "
            "downloaded_at, archived_at FROM videos WHERE downloaded_at IS NOT NULL"
        )]
        used, _free = worker.buffer_usage(self.cfg)
        stats = self.db.stats()
        return {
            "tasks": tasks,
            "videos": videos,
            "pc": {
                "online": True,
                "buffer_used": used,
                "buffer_limit": self.cfg.storage.buffer_limit_bytes,
                "archive_connected": backupmod.archive_available(self.cfg),
                "waiting": len(self.db.buffer_videos()),
                "videos": stats["videos"],
                "total_bytes": stats["bytes"],
            },
            "warn_at_percent": self.cfg.storage.warn_at_percent,
            "backup_pending": self.backup_requested,
            "backup_running": self.backup_running,
        }

    def request_backup(self) -> dict:
        self.backup_requested = True
        self._wake()
        return {
            "queued": True,
            "online": True,
            "archive_connected": backupmod.archive_available(self.cfg),
        }
