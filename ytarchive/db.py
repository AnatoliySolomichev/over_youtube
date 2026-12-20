"""Состояние архива в SQLite.

Держит очередь задач, метаданные роликов, заметки с тегами и позицию
чтения канала. Заметки живут здесь, а не только в notes.md: комментарий
можно поправить уже после того, как папка уехала на внешний диск —
тогда правка сохранится и доедет до архива при следующем подключении.
"""

from __future__ import annotations

import json
import sqlite3
import time
from dataclasses import dataclass
from pathlib import Path

SCHEMA = """
CREATE TABLE IF NOT EXISTS videos (
    video_id     TEXT PRIMARY KEY,
    url          TEXT NOT NULL,
    title        TEXT,
    channel      TEXT,
    channel_id   TEXT,
    upload_date  TEXT,
    duration     INTEGER,
    folder       TEXT,           -- путь относительно корня хранилища
    profile      TEXT,           -- каким профилем скачано
    bytes        INTEGER DEFAULT 0,
    added_at     REAL,
    downloaded_at REAL,
    archived_at  REAL            -- когда уехало на внешний диск
);

CREATE TABLE IF NOT EXISTS queue (
    id           INTEGER PRIMARY KEY AUTOINCREMENT,
    video_id     TEXT,
    url          TEXT NOT NULL,
    profile      TEXT,
    status       TEXT NOT NULL DEFAULT 'pending',
                 -- pending | running | done | failed | skipped
    message_id   INTEGER,        -- сообщение в канале-очереди
    attempts     INTEGER DEFAULT 0,
    error        TEXT,
    created_at   REAL,
    started_at   REAL,
    finished_at  REAL
);
CREATE INDEX IF NOT EXISTS idx_queue_status ON queue(status);
CREATE UNIQUE INDEX IF NOT EXISTS idx_queue_msg ON queue(message_id)
    WHERE message_id IS NOT NULL;

CREATE TABLE IF NOT EXISTS notes (
    video_id     TEXT PRIMARY KEY,
    message_id   INTEGER,
    text         TEXT,           -- комментарий без тегов
    raw          TEXT,           -- исходный текст сообщения целиком
    updated_at   REAL,
    synced_at    REAL            -- когда записано в notes.md в архиве
);

CREATE TABLE IF NOT EXISTS tags (
    tag          TEXT PRIMARY KEY,
    first_seen   REAL,
    uses         INTEGER DEFAULT 0
);

CREATE TABLE IF NOT EXISTS video_tags (
    video_id     TEXT NOT NULL,
    tag          TEXT NOT NULL,
    PRIMARY KEY (video_id, tag)
);
CREATE INDEX IF NOT EXISTS idx_video_tags_tag ON video_tags(tag);

-- Канонизация тегов: «прога» → «программирование».
CREATE TABLE IF NOT EXISTS tag_aliases (
    alias        TEXT PRIMARY KEY,
    canonical    TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS state (
    key          TEXT PRIMARY KEY,
    value        TEXT
);

-- Последнее, что домашний ПК рассказал о себе серверу. Сервер сам ничего
-- о диске не знает, поэтому /status показывает эти данные с отметкой,
-- когда агент выходил на связь.
CREATE TABLE IF NOT EXISTS agent_status (
    id           INTEGER PRIMARY KEY CHECK (id = 1),
    seen_at      REAL,
    buffer_used  INTEGER,
    buffer_limit INTEGER,
    archive_connected INTEGER,
    waiting      INTEGER,
    videos       INTEGER,
    total_bytes  INTEGER
);

-- Поручения агенту, которые он заберёт при следующем выходе на связь
-- (например, «сделай перенос на внешний диск»).
CREATE TABLE IF NOT EXISTS agent_commands (
    id           INTEGER PRIMARY KEY AUTOINCREMENT,
    command      TEXT NOT NULL,
    created_at   REAL,
    taken_at     REAL
);

-- Полнотекстовый поиск по транскриптам: «в каком видео говорили про X».
CREATE VIRTUAL TABLE IF NOT EXISTS transcripts USING fts5(
    video_id UNINDEXED,
    lang UNINDEXED,
    text,
    tokenize = 'unicode61 remove_diacritics 2'
);
"""


@dataclass
class QueueItem:
    id: int
    url: str
    profile: str | None
    video_id: str | None
    message_id: int | None
    attempts: int


class Database:
    def __init__(self, path: Path):
        path.parent.mkdir(parents=True, exist_ok=True)
        self.conn = sqlite3.connect(path, check_same_thread=False)
        self.conn.row_factory = sqlite3.Row
        # WAL: читатель канала и воркер пишут одновременно.
        self.conn.execute("PRAGMA journal_mode=WAL")
        self.conn.execute("PRAGMA foreign_keys=ON")
        self.conn.executescript(SCHEMA)
        self.conn.commit()

    def close(self) -> None:
        self.conn.close()

    # --- позиция чтения канала ---------------------------------------

    def get_state(self, key: str, default: str | None = None) -> str | None:
        row = self.conn.execute(
            "SELECT value FROM state WHERE key = ?", (key,)
        ).fetchone()
        return row["value"] if row else default

    def set_state(self, key: str, value: str) -> None:
        self.conn.execute(
            "INSERT INTO state(key, value) VALUES(?, ?) "
            "ON CONFLICT(key) DO UPDATE SET value = excluded.value",
            (key, value),
        )
        self.conn.commit()

    @property
    def last_seen_message_id(self) -> int:
        return int(self.get_state("last_seen_message_id", "0") or 0)

    @last_seen_message_id.setter
    def last_seen_message_id(self, value: int) -> None:
        self.set_state("last_seen_message_id", str(value))

    # --- очередь ------------------------------------------------------

    def enqueue(
        self,
        url: str,
        *,
        profile: str | None = None,
        video_id: str | None = None,
        message_id: int | None = None,
    ) -> int | None:
        """Ставит ссылку в очередь. Возвращает id задачи или None, если
        сообщение уже разбиралось (повторное чтение истории безопасно)."""
        try:
            cur = self.conn.execute(
                "INSERT INTO queue(video_id, url, profile, message_id, "
                "status, created_at) VALUES(?, ?, ?, ?, 'pending', ?)",
                (video_id, url, profile, message_id, time.time()),
            )
        except sqlite3.IntegrityError:
            return None
        self.conn.commit()
        return cur.lastrowid

    def next_pending(self, *, choice_window: float = 0) -> QueueItem | None:
        """Следующая задача к скачиванию.

        Задача без выбранного профиля выжидает choice_window секунд — окно,
        в которое можно нажать кнопку качества. Не нажали — она уедет
        качаться профилем по умолчанию, так что ничего не теряется.
        """
        row = self.conn.execute(
            "SELECT id, url, profile, video_id, message_id, attempts "
            "FROM queue WHERE status = 'pending' "
            "AND (profile IS NOT NULL OR created_at <= ?) "
            "ORDER BY id LIMIT 1",
            (time.time() - choice_window,),
        ).fetchone()
        return QueueItem(**dict(row)) if row else None

    def pending_count(self) -> int:
        row = self.conn.execute(
            "SELECT COUNT(*) AS n FROM queue WHERE status = 'pending'"
        ).fetchone()
        return row["n"]

    def mark(self, task_id: int, status: str, error: str | None = None) -> None:
        now = time.time()
        if status == "running":
            self.conn.execute(
                "UPDATE queue SET status = ?, started_at = ?, "
                "attempts = attempts + 1 WHERE id = ?",
                (status, now, task_id),
            )
        else:
            self.conn.execute(
                "UPDATE queue SET status = ?, finished_at = ?, error = ? "
                "WHERE id = ?",
                (status, now, error, task_id),
            )
        self.conn.commit()

    def set_task_profile(self, task_id: int, profile: str) -> None:
        self.conn.execute(
            "UPDATE queue SET profile = ? WHERE id = ?", (profile, task_id)
        )
        self.conn.commit()

    # --- ролики -------------------------------------------------------

    def video_exists(self, video_id: str) -> sqlite3.Row | None:
        return self.conn.execute(
            "SELECT * FROM videos WHERE video_id = ?", (video_id,)
        ).fetchone()

    def upsert_video(self, info: dict, folder: str, profile: str, size: int) -> None:
        self.conn.execute(
            """
            INSERT INTO videos(video_id, url, title, channel, channel_id,
                               upload_date, duration, folder, profile, bytes,
                               added_at, downloaded_at)
            VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(video_id) DO UPDATE SET
                title = excluded.title,
                folder = excluded.folder,
                profile = excluded.profile,
                bytes = excluded.bytes,
                downloaded_at = excluded.downloaded_at
            """,
            (
                info.get("id"),
                info.get("webpage_url") or info.get("original_url"),
                info.get("title"),
                info.get("channel") or info.get("uploader"),
                info.get("channel_id"),
                info.get("upload_date"),
                info.get("duration"),
                folder,
                profile,
                size,
                time.time(),
                time.time(),
            ),
        )
        self.conn.commit()

    def mark_archived(self, video_id: str) -> None:
        self.conn.execute(
            "UPDATE videos SET archived_at = ? WHERE video_id = ?",
            (time.time(), video_id),
        )
        self.conn.commit()

    def buffer_videos(self) -> list[sqlite3.Row]:
        """Ролики, лежащие в буфере и ещё не перенесённые."""
        return self.conn.execute(
            "SELECT * FROM videos WHERE archived_at IS NULL "
            "AND downloaded_at IS NOT NULL ORDER BY downloaded_at"
        ).fetchall()

    # --- заметки и теги -----------------------------------------------

    def save_note(
        self,
        video_id: str,
        *,
        text: str,
        raw: str,
        tag_list: list[str],
        message_id: int | None = None,
    ) -> None:
        """Сохраняет комментарий и теги. Вызывается и при первом появлении
        сообщения, и при каждой его правке."""
        now = time.time()
        self.conn.execute(
            """
            INSERT INTO notes(video_id, message_id, text, raw, updated_at)
            VALUES(?, ?, ?, ?, ?)
            ON CONFLICT(video_id) DO UPDATE SET
                message_id = excluded.message_id,
                text = excluded.text,
                raw = excluded.raw,
                updated_at = excluded.updated_at,
                synced_at = NULL
            """,
            (video_id, message_id, text, raw, now),
        )

        # Теги перезаписываем целиком: убранный из комментария тег должен
        # исчезнуть и здесь.
        old = {
            r["tag"]
            for r in self.conn.execute(
                "SELECT tag FROM video_tags WHERE video_id = ?", (video_id,)
            )
        }
        new = set(tag_list)

        for tag in new - old:
            self.conn.execute(
                "INSERT INTO tags(tag, first_seen, uses) VALUES(?, ?, 0) "
                "ON CONFLICT(tag) DO NOTHING",
                (tag, now),
            )
            self.conn.execute(
                "INSERT INTO video_tags(video_id, tag) VALUES(?, ?) "
                "ON CONFLICT DO NOTHING",
                (video_id, tag),
            )
            self.conn.execute(
                "UPDATE tags SET uses = uses + 1 WHERE tag = ?", (tag,)
            )

        for tag in old - new:
            self.conn.execute(
                "DELETE FROM video_tags WHERE video_id = ? AND tag = ?",
                (video_id, tag),
            )
            self.conn.execute(
                "UPDATE tags SET uses = MAX(uses - 1, 0) WHERE tag = ?", (tag,)
            )

        self.conn.commit()

    def get_note(self, video_id: str) -> sqlite3.Row | None:
        return self.conn.execute(
            "SELECT * FROM notes WHERE video_id = ?", (video_id,)
        ).fetchone()

    def video_tags(self, video_id: str) -> list[str]:
        return [
            r["tag"]
            for r in self.conn.execute(
                "SELECT tag FROM video_tags WHERE video_id = ? ORDER BY tag",
                (video_id,),
            )
        ]

    def known_tags(self, *, min_uses: int = 1) -> list[str]:
        return [
            r["tag"]
            for r in self.conn.execute(
                "SELECT tag FROM tags WHERE uses >= ? ORDER BY uses DESC",
                (min_uses,),
            )
        ]

    def tag_stats(self, limit: int = 30) -> list[sqlite3.Row]:
        return self.conn.execute(
            "SELECT tag, uses FROM tags WHERE uses > 0 "
            "ORDER BY uses DESC, tag LIMIT ?",
            (limit,),
        ).fetchall()

    def tag_registry(self) -> list[sqlite3.Row]:
        """Все теги, и с роликами, и заведённые заранее: сперва частые."""
        return self.conn.execute(
            "SELECT tag, uses, first_seen FROM tags ORDER BY uses DESC, tag"
        ).fetchall()

    def add_tags(self, tag_list: list[str]) -> int:
        """Заводит теги заранее, без роликов, — чтобы подсказки при вводе
        знали их сразу. Возвращает, сколько новых."""
        now = time.time()
        before = self.conn.total_changes
        self.conn.executemany(
            "INSERT INTO tags(tag, first_seen, uses) VALUES(?, ?, 0) "
            "ON CONFLICT(tag) DO NOTHING",
            [(t, now) for t in tag_list if t],
        )
        self.conn.commit()
        return self.conn.total_changes - before

    def merge_tag(self, old: str, new: str) -> int:
        """Сливает тег old в new: у роликов, в реестре, а дальше old сам
        превращается в new (псевдоним). new может быть и новым именем —
        тогда это переименование. Возвращает, у скольких роликов поменялось."""
        if not old or not new or old == new:
            raise ValueError("нужны два разных тега")
        row = self.conn.execute("SELECT first_seen FROM tags WHERE tag = ?", (old,)).fetchone()
        if row is None:
            raise LookupError(f"нет тега #{old}")
        self.conn.execute(
            "INSERT INTO tags(tag, first_seen, uses) VALUES(?, ?, 0) "
            "ON CONFLICT(tag) DO UPDATE SET first_seen = MIN(first_seen, excluded.first_seen)",
            (new, row["first_seen"] or time.time()),
        )
        videos = [r["video_id"] for r in self.conn.execute(
            "SELECT video_id FROM video_tags WHERE tag = ?", (old,))]
        for video_id in videos:
            self.conn.execute(
                "INSERT INTO video_tags(video_id, tag) VALUES(?, ?) ON CONFLICT DO NOTHING",
                (video_id, new),
            )
        self.conn.execute("DELETE FROM video_tags WHERE tag = ?", (old,))
        self.conn.execute(
            "UPDATE tags SET uses = (SELECT COUNT(*) FROM video_tags WHERE tag = ?) "
            "WHERE tag = ?", (new, new),
        )
        self.conn.execute("DELETE FROM tags WHERE tag = ?", (old,))
        # Цепочки не нужны: всё, что вело в old, теперь ведёт в new.
        self.conn.execute("UPDATE tag_aliases SET canonical = ? WHERE canonical = ?", (new, old))
        self.conn.execute("DELETE FROM tag_aliases WHERE alias = ?", (new,))
        self.conn.execute(
            "INSERT INTO tag_aliases(alias, canonical) VALUES(?, ?) "
            "ON CONFLICT(alias) DO UPDATE SET canonical = excluded.canonical",
            (old, new),
        )
        # Заметки помечаем: там, где по базе пишется notes.md (у агента),
        # файл перепишется с новым тегом при ближайшей сверке.
        if videos:
            marks = ",".join("?" * len(videos))
            self.conn.execute(
                f"UPDATE notes SET synced_at = NULL WHERE video_id IN ({marks})", videos)
        self.conn.commit()
        return len(videos)

    def delete_tag(self, tag: str) -> None:
        """Убирает тег из реестра — только если он ни у одного ролика."""
        row = self.conn.execute("SELECT uses FROM tags WHERE tag = ?", (tag,)).fetchone()
        if row is None:
            raise LookupError(f"нет тега #{tag}")
        used = self.conn.execute(
            "SELECT COUNT(*) AS n FROM video_tags WHERE tag = ?", (tag,)).fetchone()["n"]
        if used:
            raise ValueError(f"#{tag} стоит у {used} роликов — его можно только слить с другим")
        self.conn.execute("DELETE FROM tags WHERE tag = ?", (tag,))
        self.conn.execute("DELETE FROM tag_aliases WHERE canonical = ?", (tag,))
        self.conn.commit()

    def resolve_alias(self, tag: str) -> str:
        row = self.conn.execute(
            "SELECT canonical FROM tag_aliases WHERE alias = ?", (tag,)
        ).fetchone()
        return row["canonical"] if row else tag

    def add_alias(self, alias: str, canonical: str) -> None:
        self.conn.execute(
            "INSERT INTO tag_aliases(alias, canonical) VALUES(?, ?) "
            "ON CONFLICT(alias) DO UPDATE SET canonical = excluded.canonical",
            (alias, canonical),
        )
        self.conn.commit()

    def notes_needing_sync(self) -> list[sqlite3.Row]:
        """Заметки, правленные после последней записи в notes.md."""
        return self.conn.execute(
            "SELECT n.*, v.folder FROM notes n JOIN videos v "
            "USING(video_id) WHERE n.synced_at IS NULL OR "
            "n.updated_at > n.synced_at"
        ).fetchall()

    def mark_note_synced(self, video_id: str) -> None:
        self.conn.execute(
            "UPDATE notes SET synced_at = ? WHERE video_id = ?",
            (time.time(), video_id),
        )
        self.conn.commit()

    # --- транскрипты для поиска ---------------------------------------

    def index_transcript(self, video_id: str, lang: str, text: str) -> None:
        self.conn.execute(
            "DELETE FROM transcripts WHERE video_id = ? AND lang = ?",
            (video_id, lang),
        )
        self.conn.execute(
            "INSERT INTO transcripts(video_id, lang, text) VALUES(?, ?, ?)",
            (video_id, lang, text),
        )
        self.conn.commit()

    def search(self, query: str, limit: int = 10) -> list[sqlite3.Row]:
        return self.conn.execute(
            """
            SELECT t.video_id, t.lang, v.title, v.channel, v.folder,
                   snippet(transcripts, 2, '«', '»', '…', 12) AS excerpt
            FROM transcripts t JOIN videos v USING(video_id)
            WHERE transcripts MATCH ? ORDER BY rank LIMIT ?
            """,
            (query, limit),
        ).fetchall()

    # --- обмен с домашним ПК ------------------------------------------

    def save_agent_status(self, payload: dict) -> None:
        self.conn.execute(
            """
            INSERT INTO agent_status(id, seen_at, buffer_used, buffer_limit,
                                     archive_connected, waiting, videos,
                                     total_bytes)
            VALUES(1, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(id) DO UPDATE SET
                seen_at = excluded.seen_at,
                buffer_used = excluded.buffer_used,
                buffer_limit = excluded.buffer_limit,
                archive_connected = excluded.archive_connected,
                waiting = excluded.waiting,
                videos = excluded.videos,
                total_bytes = excluded.total_bytes
            """,
            (
                time.time(),
                payload.get("buffer_used", 0),
                payload.get("buffer_limit", 0),
                int(bool(payload.get("archive_connected"))),
                payload.get("waiting", 0),
                payload.get("videos", 0),
                payload.get("total_bytes", 0),
            ),
        )
        self.conn.commit()

    def agent_status(self) -> sqlite3.Row | None:
        return self.conn.execute(
            "SELECT * FROM agent_status WHERE id = 1"
        ).fetchone()

    def push_command(self, command: str) -> None:
        self.conn.execute(
            "INSERT INTO agent_commands(command, created_at) VALUES(?, ?)",
            (command, time.time()),
        )
        self.conn.commit()

    def take_commands(self) -> list[str]:
        rows = self.conn.execute(
            "SELECT id, command FROM agent_commands WHERE taken_at IS NULL"
        ).fetchall()
        if rows:
            self.conn.executemany(
                "UPDATE agent_commands SET taken_at = ? WHERE id = ?",
                [(time.time(), r["id"]) for r in rows],
            )
            self.conn.commit()
        return [r["command"] for r in rows]

    def claim_tasks(self, limit: int, *, choice_window: float) -> list[dict]:
        """Отдаёт агенту задания, по которым решение уже принято.

        Задание без выбранного качества выжидает choice_window — окно, пока
        можно нажать кнопку. Потом уезжает с профилем по умолчанию.
        """
        rows = self.conn.execute(
            "SELECT id, url, profile, video_id, message_id FROM queue "
            "WHERE status = 'pending' "
            "AND (profile IS NOT NULL OR created_at <= ?) "
            "ORDER BY id LIMIT ?",
            (time.time() - choice_window, limit),
        ).fetchall()
        if not rows:
            return []

        self.conn.executemany(
            "UPDATE queue SET status = 'running', started_at = ?, "
            "attempts = attempts + 1 WHERE id = ?",
            [(time.time(), r["id"]) for r in rows],
        )
        self.conn.commit()

        out = []
        for row in rows:
            item = dict(row)
            note = self.get_note(row["video_id"]) if row["video_id"] else None
            item["comment"] = note["text"] if note else ""
            item["tags"] = self.video_tags(row["video_id"]) if row["video_id"] else []
            out.append(item)
        return out

    def requeue_stale(self, older_than: float) -> int:
        """Возвращает в очередь задания, взятые агентом и не завершённые.

        Домашний ПК могли выключить прямо посреди скачивания — иначе такие
        задания навсегда остались бы в статусе running.
        """
        cur = self.conn.execute(
            "UPDATE queue SET status = 'pending' WHERE status = 'running' "
            "AND started_at < ?",
            (time.time() - older_than,),
        )
        self.conn.commit()
        return cur.rowcount

    def stats(self) -> dict:
        row = self.conn.execute(
            "SELECT COUNT(*) AS videos, COALESCE(SUM(bytes), 0) AS bytes, "
            "SUM(archived_at IS NULL) AS in_buffer FROM videos"
        ).fetchone()
        return dict(row)
