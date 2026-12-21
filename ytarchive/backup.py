"""Перенос буфера на внешний диск.

Работает через rsync: докачивает прерванное с места обрыва и не копирует
то, что уже перенесено. Воткнутый в середине переноса и выдернутый диск
не портит архив — следующий запуск продолжит с того же места.
"""

from __future__ import annotations

import logging
import shutil
import subprocess
from dataclasses import dataclass, field
from pathlib import Path

from . import storage
from .config import Config
from .db import Database

log = logging.getLogger(__name__)


class ArchiveUnavailable(RuntimeError):
    """Внешний диск не подключён."""


@dataclass
class BackupReport:
    moved: int = 0
    bytes_moved: int = 0
    freed: int = 0
    failed: list[str] = field(default_factory=list)
    notes_synced: int = 0


def _nearest_existing(path: Path) -> Path:
    while not path.exists() and path != path.parent:
        path = path.parent
    return path


def archive_available(cfg: Config) -> bool:
    """Проверяет, что архивный диск именно подключён.

    Архив — папка на внешнем диске (например, /media/solo/<диск>/YouTube_archive)
    или сама точка монтирования. Диск подключён, если эта папка — или ближайшая
    существующая над ней, когда папки ещё нет, — лежит на другом разделе, чем
    архив на ПК. Иначе мы бы писали в системный раздел вместо внешнего: в пустую
    точку монтирования отключённого диска.
    """
    try:
        target = _nearest_existing(cfg.storage.archive).stat().st_dev
        local = _nearest_existing(cfg.storage.buffer).stat().st_dev
    except OSError:
        return False
    return target != local


def _rsync(src: Path, dst: Path) -> None:
    dst.mkdir(parents=True, exist_ok=True)
    cmd = [
        "rsync",
        "-a",              # права, времена, рекурсивно
        "--partial",       # оставить недокачанное для продолжения
        "--inplace",       # дописывать в тот же файл, а не во временный
        "--no-compress",   # видео уже сжато, CPU тратить незачем
        f"{src}/",
        f"{dst}/",
    ]
    result = subprocess.run(cmd, capture_output=True, text=True)
    if result.returncode != 0:
        raise RuntimeError(result.stderr.strip() or f"rsync вернул {result.returncode}")


def sync_note(cfg: Config, db: Database, video_id: str) -> bool:
    """Переписывает notes.md ролика там, где он лежит: в буфере на ПК и, если
    ролик уже перенесён, на внешнем диске. True — notes.md везде свежий;
    False — ролик ещё качается или диск не подключён: тогда notes.md
    допишет скачивание или следующий перенос."""
    video = db.video_exists(video_id)
    note = db.get_note(video_id)
    if video is None or note is None or not video["folder"]:
        return False

    def write(folder: Path) -> None:
        storage.write_notes(
            folder,
            comment=note["text"] or "",
            tag_list=db.video_tags(video_id),
            url=video["url"] or "",
            title=video["title"] or folder.name,
            updated=note["updated_at"],
        )

    in_buffer = cfg.storage.buffer / video["folder"]
    if in_buffer.is_dir():
        write(in_buffer)
    if video["archived_at"]:
        on_disk = cfg.storage.archive / video["folder"]
        done = archive_available(cfg) and on_disk.is_dir()
        if done:
            write(on_disk)
    else:
        done = in_buffer.is_dir()
    if done:
        db.mark_note_synced(video_id)
    return done


def run(cfg: Config, db: Database) -> BackupReport:
    if not archive_available(cfg):
        raise ArchiveUnavailable(
            f"Архивный диск не подключён ({cfg.storage.archive}). "
            f"Воткни его и запусти перенос снова."
        )

    report = BackupReport()

    # Сначала — правки заметок к тому, что уже уехало на диск. Заметку можно
    # поправить и через месяц после скачивания.
    for note in db.notes_needing_sync():
        try:
            if sync_note(cfg, db, note["video_id"]):
                report.notes_synced += 1
        except OSError as exc:
            log.warning("не удалось обновить notes.md у %s: %s", note["video_id"], exc)

    for row in db.buffer_videos():
        src = cfg.storage.buffer / row["folder"]
        if not src.is_dir():
            # Папку унесли руками — считаем перенесённой, чтобы не висела.
            db.mark_archived(row["video_id"])
            continue

        dst = cfg.storage.archive / row["folder"]
        try:
            _rsync(src, dst)
        except RuntimeError as exc:
            log.error("перенос %s не удался: %s", src, exc)
            report.failed.append(f"{row['title']}: {exc}")
            continue

        size = storage.dir_size(src)
        report.moved += 1
        report.bytes_moved += size
        db.mark_archived(row["video_id"])

        if cfg.storage.clean_after_backup:
            # Сверяем размеры перед удалением: лучше оставить дубль в буфере,
            # чем стереть исходник после неполного переноса.
            if storage.dir_size(dst) >= size:
                shutil.rmtree(src, ignore_errors=True)
                report.freed += size
                _prune_empty(src.parent, cfg.storage.buffer)
            else:
                report.failed.append(
                    f"{row['title']}: на диске меньше байт, чем в буфере — "
                    f"оставил исходник"
                )

    _backup_database(cfg, db)
    return report


def _prune_empty(folder: Path, stop_at: Path) -> None:
    """Убирает опустевшие папки каналов, не трогая корень буфера."""
    while folder != stop_at and folder.is_dir() and not any(folder.iterdir()):
        folder.rmdir()
        folder = folder.parent


def _backup_database(cfg: Config, db: Database) -> None:
    """Кладёт снимок БД на архивный диск.

    Через VACUUM INTO, а не копированием файла: база работает в режиме WAL,
    и простая копия на ходу может оказаться неконсистентной.
    """
    target = cfg.storage.archive / ".ytarchive"
    target.mkdir(parents=True, exist_ok=True)
    snapshot = target / "archive.db"
    try:
        snapshot.unlink(missing_ok=True)
        db.conn.execute("VACUUM INTO ?", (str(snapshot),))
    except Exception as exc:
        log.warning("снимок базы не сделан: %s", exc)


def status(cfg: Config, db: Database) -> dict:
    used = storage.dir_size(cfg.storage.buffer)
    limit = cfg.storage.buffer_limit_bytes
    pending = db.buffer_videos()
    return {
        "used": used,
        "limit": limit,
        "percent": (used / limit * 100) if limit else 0,
        "waiting": len(pending),
        "archive_connected": archive_available(cfg),
        "queue": db.pending_count(),
    }
