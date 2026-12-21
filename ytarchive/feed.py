"""Лента подписок: что вышло на каналах и что из этого уже просмотрено.

Живёт на сервере рядом с очередью архива, поэтому одна на все устройства
и работает, даже когда домашний ПК выключен.

Порядок задаёт sort_at: новые сверху, смотрится снизу вверх. Обычно
sort_at — время публикации. «Отложить» меняет только его: ролик
переезжает выше и остаётся непросмотренным.
"""

from __future__ import annotations

import asyncio
import logging
import sqlite3
import time
from collections.abc import Iterable

import aiohttp

from . import links, rss

log = logging.getLogger(__name__)

FEED_SCHEMA = """
-- Подписки. subscribed_at = NULL — подписка снята: ролики канала из ленты
-- прячутся, но не удаляются, и вернутся вместе с подпиской.
CREATE TABLE IF NOT EXISTS channels (
    channel_id    TEXT PRIMARY KEY,
    title         TEXT,
    subscribed_at REAL,
    source        TEXT,            -- takeout | app
    checked_at    REAL,            -- последняя попытка забрать RSS
    ok_at         REAL,            -- последняя удачная
    error         TEXT,            -- последняя ошибка; NULL после удачи
    fail_count    INTEGER NOT NULL DEFAULT 0
);

CREATE TABLE IF NOT EXISTS feed (
    video_id      TEXT PRIMARY KEY,
    channel_id    TEXT,
    channel_title TEXT,
    title         TEXT,
    published_at  REAL,
    is_short      INTEGER NOT NULL DEFAULT 0,
    source        TEXT NOT NULL DEFAULT 'rss',   -- rss | manual
    added_at      REAL NOT NULL,                 -- когда появился у нас
    sort_at       REAL NOT NULL,                 -- место в ленте
    state         TEXT NOT NULL DEFAULT 'new',
                  -- new | started | watched | dismissed | archived | someday
    position      REAL NOT NULL DEFAULT 0,       -- секунда, где остановился
    duration      INTEGER,
    state_at      REAL
);
CREATE INDEX IF NOT EXISTS idx_feed_state_sort ON feed(state, sort_at);
CREATE INDEX IF NOT EXISTS idx_feed_channel ON feed(channel_id);

-- Всё, что когда-либо смотрел, в том числе вне ленты. Ролик отсюда,
-- пришедший из RSS, сразу встаёт просмотренным.
CREATE TABLE IF NOT EXISTS watch_history (
    video_id      TEXT PRIMARY KEY,
    watched_at    REAL,
    source        TEXT             -- takeout | app
);

-- Ролики ленты, скачанные на домашний ПК. Сами не удаляются: файл лежит,
-- пока в приложении не решишь — удалить или в архив.
CREATE TABLE IF NOT EXISTS pc_cache (
    video_id      TEXT PRIMARY KEY,
    status        TEXT NOT NULL,
                  -- cached | later | failed | skipped | delete | deleted
    bytes         INTEGER NOT NULL DEFAULT 0,
    path          TEXT,            -- файл относительно папки ленты на ПК
    error         TEXT,
    attempts      INTEGER NOT NULL DEFAULT 0,
    updated_at    REAL
);
"""

STATES = frozenset({"new", "started", "watched", "dismissed", "archived", "someday"})

# Скачивание на ПК: сколько раз пробовать ролик, который не скачался, и через
# сколько повторять. «later» — трансляция или премьера, которая ещё не
# закончилась: ждём без счёта попыток.
CACHE_ATTEMPTS = 3
CACHE_RETRY_SECONDS = 3600
CACHE_STATUSES = frozenset({"cached", "later", "failed", "skipped", "deleted"})
# Видны в ленте только эти; просмотренное и отклонённое из неё уходит.
_ACTIVE = "('new', 'started')"

# Во сколько раз максимум растёт пауза перед повтором для канала с ошибками.
_MAX_BACKOFF = 16

# Как часто проверять канал — по тому, сколько дней назад вышел его последний
# ролик: (не старше, во сколько раз реже базового интервала). Живые каналы
# проверяются каждые refresh_minutes, заброшенные — в разы реже: 464 подписки
# раз в 5 минут — это запрос в секунду без перерыва, и YouTube может начать
# отбивать сервер.
_ACTIVITY = ((7, 1), (30, 3), (365, 12))
_DORMANT = 36   # больше года тишины или роликов нет вовсе


def activity_factor(newest: float | None, now: float) -> int:
    if not newest:
        return _DORMANT
    days = (now - newest) / 86400
    return next((factor for limit, factor in _ACTIVITY if days <= limit), _DORMANT)


class NotFound(LookupError):
    """Нет такого ролика в ленте или такой подписки."""


def _item(row: sqlite3.Row) -> dict:
    item = dict(row)
    item["is_short"] = bool(item["is_short"])
    item["url"] = links.canonical(item["video_id"])
    item["thumbnail"] = f"https://i.ytimg.com/vi/{item['video_id']}/hqdefault.jpg"
    return item


class Feed:
    def __init__(self, conn: sqlite3.Connection):
        self.conn = conn
        conn.row_factory = sqlite3.Row
        conn.executescript(FEED_SCHEMA)
        conn.commit()
        # Будит агента, который ждёт, что стереть с ПК (wait_cache_deletions).
        self._deletions = asyncio.Event()

    # --- подписки -----------------------------------------------------

    def _subscribe(self, channel_id: str, title: str, source: str) -> bool:
        if not links.is_channel_id(channel_id):
            raise ValueError(f"не похоже на id канала: {channel_id!r}")
        row = self.conn.execute(
            "SELECT subscribed_at FROM channels WHERE channel_id = ?",
            (channel_id,),
        ).fetchone()
        if row is not None and row["subscribed_at"] is not None:
            return False
        self.conn.execute(
            """
            INSERT INTO channels(channel_id, title, subscribed_at, source)
            VALUES(?, ?, ?, ?)
            ON CONFLICT(channel_id) DO UPDATE SET
                subscribed_at = excluded.subscribed_at,
                source = excluded.source,
                title = COALESCE(NULLIF(excluded.title, ''), channels.title)
            """,
            (channel_id, title or "", time.time(), source),
        )
        return True

    def subscribe(self, channel_id: str, title: str = "", *,
                  source: str = "app") -> bool:
        """Подписывает на канал. True — подписки не было (новая или
        возвращённая). Ролики канала появятся при ближайшем обходе RSS."""
        added = self._subscribe(channel_id, title, source)
        self.conn.commit()
        return added

    def unsubscribe(self, channel_id: str) -> bool:
        cur = self.conn.execute(
            "UPDATE channels SET subscribed_at = NULL "
            "WHERE channel_id = ? AND subscribed_at IS NOT NULL",
            (channel_id,),
        )
        self.conn.commit()
        return cur.rowcount > 0

    def channels(self) -> list[dict]:
        rows = self.conn.execute(
            f"""
            SELECT c.channel_id, c.title, c.subscribed_at, c.source,
                   c.checked_at, c.ok_at, c.error, c.fail_count,
                   (SELECT COUNT(*) FROM feed f
                    WHERE f.channel_id = c.channel_id
                      AND f.state IN {_ACTIVE}) AS unwatched
            FROM channels c
            WHERE c.subscribed_at IS NOT NULL
            ORDER BY c.title COLLATE NOCASE, c.channel_id
            """
        ).fetchall()
        return [dict(r) for r in rows]

    def due_channels(self, interval: float, *, force: bool = False,
                     now: float | None = None) -> list[str]:
        """Каналы, которые пора проверить; первыми — ни разу не проверенные.

        Интервал растёт для каналов, которые давно ничего не выпускали
        (activity_factor). После ошибки канал ждёт ещё дольше: пауза
        удваивается с каждой неудачей подряд, пока не вырастет в 16 раз.
        404 от RSS бывает и у живых каналов, поэтому совсем канал не бросаем.
        """
        now = time.time() if now is None else now
        rows = self.conn.execute(
            "SELECT c.channel_id, c.checked_at, c.fail_count, "
            "  (SELECT MAX(f.published_at) FROM feed f "
            "   WHERE f.channel_id = c.channel_id AND f.source = 'rss') AS newest "
            "FROM channels c "
            "WHERE c.subscribed_at IS NOT NULL "
            "ORDER BY c.checked_at IS NOT NULL, c.checked_at"
        ).fetchall()
        due = []
        for row in rows:
            if force or row["checked_at"] is None:
                due.append(row["channel_id"])
                continue
            backoff = min(2 ** min(row["fail_count"], 8), _MAX_BACKOFF)
            factor = activity_factor(row["newest"], now)
            if row["checked_at"] + interval * factor * backoff <= now:
                due.append(row["channel_id"])
        return due

    def record_check(self, channel_id: str, *, error: str | None = None,
                     title: str = "") -> None:
        now = time.time()
        if error is None:
            self.conn.execute(
                "UPDATE channels SET checked_at = ?, ok_at = ?, error = NULL, "
                "fail_count = 0, title = COALESCE(NULLIF(?, ''), title) "
                "WHERE channel_id = ?",
                (now, now, title, channel_id),
            )
        else:
            self.conn.execute(
                "UPDATE channels SET checked_at = ?, error = ?, "
                "fail_count = fail_count + 1 WHERE channel_id = ?",
                (now, error, channel_id),
            )
        self.conn.commit()

    # --- ролики -------------------------------------------------------

    def get(self, video_id: str) -> dict | None:
        row = self.conn.execute(
            "SELECT f.*, p.status AS cache FROM feed f "
            "LEFT JOIN pc_cache p ON p.video_id = f.video_id "
            "WHERE f.video_id = ?",
            (video_id,),
        ).fetchone()
        return _item(row) if row else None

    def _top_sort_at(self, now: float) -> float:
        """Место над всем, что сейчас в ленте. Ролики, которые выйдут
        позже, встанут ещё выше: у них время публикации больше."""
        row = self.conn.execute(
            f"SELECT MAX(sort_at) AS top FROM feed WHERE state IN {_ACTIVE}"
        ).fetchone()
        return now if row["top"] is None else max(now, row["top"] + 1)

    def add_entries(self, entries: Iterable[rss.Entry]) -> int:
        """Кладёт в ленту ролики из RSS. Возвращает, сколько пришло новых
        непросмотренных.

        У известного ролика обновляется только название: авторы часто
        меняют его в первые часы. Ролик из истории просмотров встаёт
        сразу просмотренным и в ленте не показывается.
        """
        now = time.time()
        fresh = 0
        for entry in entries:
            if not links.is_video_id(entry.video_id):
                continue
            known = self.conn.execute(
                "SELECT 1 FROM feed WHERE video_id = ?", (entry.video_id,)
            ).fetchone()
            if known:
                self.conn.execute(
                    "UPDATE feed SET title = COALESCE(NULLIF(?, ''), title), "
                    "channel_title = COALESCE(NULLIF(?, ''), channel_title), "
                    "channel_id = COALESCE(NULLIF(channel_id, ''), ?), "
                    "is_short = MAX(is_short, ?) "
                    "WHERE video_id = ?",
                    (entry.title, entry.channel_title, entry.channel_id,
                     int(entry.is_short), entry.video_id),
                )
                continue

            seen = self.conn.execute(
                "SELECT 1 FROM watch_history WHERE video_id = ?",
                (entry.video_id,),
            ).fetchone()
            state = "watched" if seen else "new"
            published = entry.published_at or now
            self.conn.execute(
                """
                INSERT INTO feed(video_id, channel_id, channel_title, title,
                                 published_at, is_short, source, added_at,
                                 sort_at, state, state_at)
                VALUES(?, ?, ?, ?, ?, ?, 'rss', ?, ?, ?, ?)
                """,
                (entry.video_id, entry.channel_id, entry.channel_title,
                 entry.title, published, int(entry.is_short), now, published,
                 state, now),
            )
            fresh += state == "new"
        self.conn.commit()
        return fresh

    def add_video(self, video_id: str, *, title: str = "",
                  channel_id: str = "", channel_title: str = "",
                  published_at: float | None = None,
                  duration: int | None = None,
                  is_short: bool = False) -> dict:
        """Ролик вручную — из похожих или через «Поделиться».

        Встаёт в самый верх, то есть смотрится после всего, что сейчас в
        ленте. Уже просмотренный возвращается непросмотренным. Добавленный
        вручную виден и без подписки на его канал.
        """
        if not links.is_video_id(video_id):
            raise ValueError(f"не похоже на id ролика: {video_id!r}")
        now = time.time()
        top = self._top_sort_at(now)
        if self.get(video_id):
            self.conn.execute(
                f"""
                UPDATE feed SET
                    sort_at = ?,
                    source = 'manual',
                    title = COALESCE(NULLIF(title, ''), ?),
                    channel_title = COALESCE(NULLIF(channel_title, ''), ?),
                    state_at = CASE WHEN state IN {_ACTIVE}
                                    THEN state_at ELSE ? END,
                    state = CASE WHEN state IN {_ACTIVE}
                                 THEN state ELSE 'new' END
                WHERE video_id = ?
                """,
                (top, title, channel_title, now, video_id),
            )
        else:
            self.conn.execute(
                """
                INSERT INTO feed(video_id, channel_id, channel_title, title,
                                 published_at, is_short, source, added_at,
                                 sort_at, state, duration, state_at)
                VALUES(?, ?, ?, ?, ?, ?, 'manual', ?, ?, 'new', ?, ?)
                """,
                (video_id, channel_id, channel_title, title,
                 published_at or now, int(is_short), now, top, duration, now),
            )
        self.conn.commit()
        return self.get(video_id)

    def to_someday(self, video_id: str, *, title: str = "",
                   channel_id: str = "", channel_title: str = "",
                   published_at: float | None = None,
                   duration: int | None = None,
                   is_short: bool = False) -> dict:
        """«Посмотреть когда-нибудь»: ролик уходит из ленты в свой список,
        а телефон скачивает его, чтобы смотреть без интернета. Годится и для
        ролика не из ленты — например, из похожих."""
        if not links.is_video_id(video_id):
            raise ValueError(f"не похоже на id ролика: {video_id!r}")
        now = time.time()
        if self.get(video_id):
            self.conn.execute(
                """
                UPDATE feed SET state = 'someday', state_at = ?,
                    title = COALESCE(NULLIF(title, ''), ?),
                    channel_title = COALESCE(NULLIF(channel_title, ''), ?),
                    duration = COALESCE(duration, ?)
                WHERE video_id = ?
                """,
                (now, title, channel_title, duration, video_id),
            )
        else:
            self.conn.execute(
                """
                INSERT INTO feed(video_id, channel_id, channel_title, title,
                                 published_at, is_short, source, added_at,
                                 sort_at, state, duration, state_at)
                VALUES(?, ?, ?, ?, ?, ?, 'manual', ?, ?, 'someday', ?, ?)
                """,
                (video_id, channel_id, channel_title, title, published_at or now,
                 int(is_short), now, published_at or now, duration, now),
            )
        self.conn.commit()
        return self.get(video_id)

    def add_archived(self, video_id: str, *, title: str = "",
                     channel_id: str = "", channel_title: str = "",
                     published_at: float | None = None,
                     duration: int | None = None,
                     is_short: bool = False) -> dict:
        """Ролик не из ленты (из похожих), отправленный в архив: заводим его
        сразу в истории, а не в ленте — смотреть его потом никто не просил.
        Ролик, который в ленте уже есть, остаётся, где был."""
        if not links.is_video_id(video_id):
            raise ValueError(f"не похоже на id ролика: {video_id!r}")
        if not self.get(video_id):
            now = time.time()
            self.conn.execute(
                """
                INSERT INTO feed(video_id, channel_id, channel_title, title,
                                 published_at, is_short, source, added_at,
                                 sort_at, state, duration, state_at)
                VALUES(?, ?, ?, ?, ?, ?, 'manual', ?, ?, 'archived', ?, ?)
                """,
                (video_id, channel_id, channel_title, title, published_at or now,
                 int(is_short), now, published_at or now, duration, now),
            )
            self.conn.commit()
        return self.get(video_id)

    def missing_durations(self, limit: int = 200) -> list[tuple[str, str]]:
        """Ролики ленты без длительности: (id, канал). RSS её не отдаёт.
        Shorts не в счёт — они и так короткие, а на странице канала их
        длительности нет."""
        rows = self.conn.execute(
            """
            SELECT video_id, channel_id FROM feed
            WHERE duration IS NULL AND is_short = 0
              AND state IN ('new', 'started', 'someday')
              AND channel_id IS NOT NULL AND channel_id != ''
            ORDER BY sort_at
            LIMIT ?
            """,
            (limit,),
        ).fetchall()
        return [(r["video_id"], r["channel_id"]) for r in rows]

    def set_durations(self, durations: dict[str, int]) -> int:
        """Длительности со страницы канала. Ту, что прислал плеер, не
        трогаем: она точнее. Возвращает, скольким роликам дописали."""
        before = self.conn.total_changes
        self.conn.executemany(
            "UPDATE feed SET duration = ? WHERE video_id = ? AND duration IS NULL",
            [(int(d), v) for v, d in durations.items() if d and d > 0],
        )
        self.conn.commit()
        return self.conn.total_changes - before

    def someday(self) -> list[dict]:
        """«Посмотреть когда-нибудь» — сперва отложенное последним."""
        rows = self.conn.execute(
            """
            SELECT f.*, p.status AS cache FROM feed f
            LEFT JOIN pc_cache p ON p.video_id = f.video_id
            WHERE f.state = 'someday'
            ORDER BY f.state_at DESC, f.video_id
            """
        ).fetchall()
        return [_item(r) for r in rows]

    def items(self, *, shorts: bool = True) -> list[dict]:
        """Лента сверху вниз: первым идёт самый свежий — он смотрится
        последним. Каналы, от которых отписался, не показываются."""
        no_shorts = "" if shorts else "AND f.is_short = 0"
        rows = self.conn.execute(
            f"""
            SELECT f.*, p.status AS cache FROM feed f
            LEFT JOIN channels c ON c.channel_id = f.channel_id
            LEFT JOIN pc_cache p ON p.video_id = f.video_id
            WHERE f.state IN {_ACTIVE}
              AND (f.source != 'rss' OR c.subscribed_at IS NOT NULL)
              {no_shorts}
            ORDER BY f.sort_at DESC, f.video_id
            """
        ).fetchall()
        return [_item(r) for r in rows]

    def set_state(self, video_id: str, state: str) -> dict | None:
        """Просмотрено, «удалить» (dismissed) или обратно в ленту (отмена).
        None — такого ролика нет.

        Ролик в состоянии archived — из истории, ушедший в архив не из
        ленты: досмотренным или «удалённым» он не становится, иначе пропал
        бы из истории архива. Вернуть его в ленту можно."""
        if state not in STATES:
            raise ValueError(
                f"неизвестное состояние {state!r}, бывает: "
                f"{', '.join(sorted(STATES))}"
            )
        cur = self.conn.execute(
            "UPDATE feed SET state = ?, state_at = ? WHERE video_id = ? "
            "AND NOT (state = 'archived' AND ? IN ('watched', 'dismissed', 'started'))",
            (state, time.time(), video_id, state),
        )
        if not cur.rowcount and self.get(video_id) is not None:
            return self.get(video_id)
        self.conn.commit()
        if not cur.rowcount:
            return None
        if state == "dismissed":
            self._drop_copies([video_id])
        return self.get(video_id)

    def _drop_copies(self, video_ids: list[str]) -> None:
        """«Удалить» — значит и копию с ПК: решение уже принято (2026-12-20)."""
        if not video_ids:
            return
        marks = ",".join("?" * len(video_ids))
        cur = self.conn.execute(
            f"UPDATE pc_cache SET status = 'delete', updated_at = ? "
            f"WHERE status = 'cached' AND video_id IN ({marks})",
            (time.time(), *video_ids),
        )
        self.conn.commit()
        if cur.rowcount:
            self._deletions.set()

    def set_position(self, video_id: str, position: float,
                     duration: int | None = None) -> dict | None:
        """Где остановился. Новый ролик с позицией становится начатым и
        остаётся в ленте, пока его не отметят просмотренным."""
        if position < 0:
            raise ValueError("позиция не может быть отрицательной")
        cur = self.conn.execute(
            """
            UPDATE feed SET
                position = ?,
                duration = COALESCE(?, duration),
                state_at = CASE WHEN state = 'new' AND ? > 0
                                THEN ? ELSE state_at END,
                state = CASE WHEN state = 'new' AND ? > 0
                             THEN 'started' ELSE state END
            WHERE video_id = ?
            """,
            (position, duration, position, time.time(), position, video_id),
        )
        self.conn.commit()
        return self.get(video_id) if cur.rowcount else None

    def move(self, video_id: str, *, up: int | None = None,
             above: str | None = None, shorts: bool = True) -> dict:
        """Отложить, не убирая из ленты.

        Без параметров — в самый верх: после всего, что сейчас в ленте.
        up=N — на N роликов вверх, above=id — сразу над этим роликом.
        Позиции считаются по видимой ленте (shorts=False — без Shorts).
        """
        visible = self.items(shorts=shorts)
        ids = [i["video_id"] for i in visible]
        if video_id not in ids:
            raise NotFound("этого ролика нет в ленте")
        index = ids.index(video_id)
        rest = visible[:index] + visible[index + 1:]

        if above is not None:
            others = [i["video_id"] for i in rest]
            if above not in others:
                raise NotFound("ролика, над которым ставить, нет в ленте")
            slot = others.index(above)
        elif up is not None:
            if up < 1:
                raise ValueError("up — не меньше 1")
            slot = max(index - up, 0)
        else:
            slot = 0

        if slot == 0:
            sort_at = self._top_sort_at(time.time())
        else:
            # Между соседями. При одинаковом времени публикации у соседей
            # ролик может встать на место рядом — для ленты это не важно.
            sort_at = (rest[slot - 1]["sort_at"] + rest[slot]["sort_at"]) / 2

        self.conn.execute(
            "UPDATE feed SET sort_at = ? WHERE video_id = ?",
            (sort_at, video_id),
        )
        self.conn.commit()
        return self.get(video_id)

    def mark_older(self, video_id: str, *, state: str = "watched",
                   inclusive: bool = False) -> int:
        """«Отметить всё старше этого»: всё, что в ленте ниже ролика.
        Нужно после первого импорта и после долгого перерыва."""
        if state not in ("watched", "dismissed"):
            raise ValueError("отмечать можно как watched или dismissed")
        item = self.get(video_id)
        if item is None:
            raise NotFound("этого ролика нет в ленте")
        op = "<=" if inclusive else "<"
        ids = [r["video_id"] for r in self.conn.execute(
            f"SELECT video_id FROM feed WHERE state IN {_ACTIVE} AND sort_at {op} ?",
            (item["sort_at"],),
        )]
        cur = self.conn.execute(
            f"UPDATE feed SET state = ?, state_at = ? "
            f"WHERE state IN {_ACTIVE} AND sort_at {op} ?",
            (state, time.time(), item["sort_at"]),
        )
        self.conn.commit()
        if state == "dismissed":
            self._drop_copies(ids)
        return cur.rowcount

    # --- импорт -------------------------------------------------------

    def import_data(self, subscriptions: Iterable[tuple[str, str]] = (),
                    watched: Iterable[tuple[str, float | None]] = (),
                    *, source: str = "takeout") -> dict:
        """Подписки и история просмотров — обычно из Google Takeout.

        История нужна, чтобы лента не началась с сотен роликов, которые уже
        видел: такие сразу встают просмотренными. Повторный импорт ничего
        не портит — известное пропускается.
        """
        added = skipped = 0
        for channel_id, title in subscriptions:
            try:
                added += self._subscribe(channel_id, title, source)
            except ValueError:
                skipped += 1

        rows = [(vid, ts, source) for vid, ts in watched if links.is_video_id(vid)]
        before = self.conn.total_changes
        self.conn.executemany(
            "INSERT OR IGNORE INTO watch_history(video_id, watched_at, source) "
            "VALUES(?, ?, ?)",
            rows,
        )
        history_added = self.conn.total_changes - before

        cur = self.conn.execute(
            f"UPDATE feed SET state = 'watched', state_at = ? "
            f"WHERE state IN {_ACTIVE} "
            f"AND video_id IN (SELECT video_id FROM watch_history)",
            (time.time(),),
        )
        marked = cur.rowcount
        self.conn.commit()

        total = self.conn.execute(
            "SELECT COUNT(*) AS n FROM channels WHERE subscribed_at IS NOT NULL"
        ).fetchone()["n"]
        return {
            "subscriptions_added": added,
            "subscriptions_skipped": skipped,
            "subscriptions_total": total,
            "history_added": history_added,
            "feed_marked": marked,
        }

    # --- лента на ПК ---------------------------------------------------

    def cache_candidates(self, limit: int = 1, *,
                         now: float | None = None) -> list[dict]:
        """Что домашнему ПК скачать следующим: непросмотренное из ленты, кроме
        Shorts, в порядке просмотра — снизу вверх, то есть сперва то, до
        чего дойдёшь раньше. Не скачавшееся пробуем снова не чаще раза
        в час и не больше CACHE_ATTEMPTS раз."""
        now = time.time() if now is None else now
        retry_before = now - CACHE_RETRY_SECONDS
        rows = self.conn.execute(
            f"""
            SELECT f.video_id, f.title, f.channel_title, f.published_at
            FROM feed f
            LEFT JOIN pc_cache p ON p.video_id = f.video_id
            LEFT JOIN channels c ON c.channel_id = f.channel_id
            WHERE f.state IN {_ACTIVE}
              AND f.is_short = 0
              AND (f.source != 'rss' OR c.subscribed_at IS NOT NULL)
              AND (p.video_id IS NULL
                   OR (p.status = 'later' AND p.updated_at < ?)
                   OR (p.status = 'failed' AND p.attempts < ?
                       AND p.updated_at < ?))
            ORDER BY f.sort_at, f.video_id
            LIMIT ?
            """,
            (retry_before, CACHE_ATTEMPTS, retry_before, limit),
        ).fetchall()
        return [dict(r, url=links.canonical(r["video_id"])) for r in rows]

    def record_cache(self, video_id: str, status: str, *, size: int = 0,
                     path: str | None = None, error: str | None = None) -> None:
        """Отчёт ПК о ролике: скачан, отложен, не вышел, пропущен, удалён."""
        if status not in CACHE_STATUSES:
            raise ValueError(f"неизвестный статус {status!r}")
        if not links.is_video_id(video_id):
            raise ValueError(f"не похоже на id ролика: {video_id!r}")
        self.conn.execute(
            """
            INSERT INTO pc_cache(video_id, status, bytes, path, error,
                                 attempts, updated_at)
            VALUES(?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(video_id) DO UPDATE SET
                status = excluded.status,
                bytes = excluded.bytes,
                path = COALESCE(excluded.path, pc_cache.path),
                error = excluded.error,
                attempts = pc_cache.attempts + excluded.attempts,
                updated_at = excluded.updated_at
            """,
            (video_id, status, size, path, error, int(status == "failed"),
             time.time()),
        )
        self.conn.commit()

    def request_cache_delete(self, video_id: str) -> dict | None:
        """«Удалить с ПК»: файл сотрёт агент — сразу, если ПК включён (он
        ждёт в wait_cache_deletions), иначе когда выйдет на связь.
        None — на ПК этого ролика нет."""
        cur = self.conn.execute(
            "UPDATE pc_cache SET status = 'delete', updated_at = ? "
            "WHERE video_id = ? AND status = 'cached'",
            (time.time(), video_id),
        )
        self.conn.commit()
        if not cur.rowcount:
            return None
        self._deletions.set()
        return self.get(video_id)

    def cache_deletions(self) -> list[dict]:
        """Что агенту стереть с ПК по решению из приложения."""
        rows = self.conn.execute(
            "SELECT video_id, path FROM pc_cache WHERE status = 'delete'"
        ).fetchall()
        return [dict(r) for r in rows]

    async def wait_cache_deletions(self, timeout: float) -> list[dict]:
        """Длинный опрос для агента: есть что стереть — отвечает сразу, нет —
        ждёт до timeout секунд, пока в приложении не нажмут «Удалить с ПК».
        Так файл исчезает через секунду, а не между скачиваниями ленты."""
        loop = asyncio.get_running_loop()
        deadline = loop.time() + timeout
        while True:
            # Сбросить до проверки: удаление, пришедшее после неё, разбудит снова.
            self._deletions.clear()
            items = self.cache_deletions()
            remaining = deadline - loop.time()
            if items or remaining <= 0:
                return items
            try:
                await asyncio.wait_for(self._deletions.wait(), remaining)
            except TimeoutError:
                pass

    def history(self, limit: int = 100) -> list[dict]:
        """Недавно просмотренное, отклонённое и отправленное в архив — сперва
        самое свежее. Отсюда можно решить уже после просмотра: в архив или
        вернуть в ленту, — в том числе для Shorts и роликов, которых нет на ПК."""
        limit = max(1, min(int(limit), 500))
        rows = self.conn.execute(
            """
            SELECT f.*, p.status AS cache, p.bytes AS cache_bytes
            FROM feed f LEFT JOIN pc_cache p ON p.video_id = f.video_id
            WHERE f.state IN ('watched', 'dismissed', 'archived')
              AND f.state_at IS NOT NULL
            ORDER BY f.state_at DESC, f.video_id
            LIMIT ?
            """,
            (limit,),
        ).fetchall()
        return [_item(r) for r in rows]

    def cached_items(self) -> list[dict]:
        """Всё, что лежит на ПК. Сперва ждущее решения — просмотренное,
        отклонённое, отправленное в архив; потом непросмотренное по порядку
        просмотра."""
        rows = self.conn.execute(
            f"""
            SELECT f.*, p.status AS cache, p.bytes AS cache_bytes
            FROM pc_cache p JOIN feed f ON f.video_id = p.video_id
            WHERE p.status IN ('cached', 'delete')
            ORDER BY f.state IN {_ACTIVE},
                     CASE WHEN f.state IN {_ACTIVE} THEN f.sort_at
                          ELSE -f.state_at END
            """
        ).fetchall()
        return [_item(r) for r in rows]

    def cache_summary(self) -> dict:
        """Сколько роликов на ПК, сколько места и сколько ждёт решения."""
        row = self.conn.execute(
            """
            SELECT COUNT(*) AS count,
                   COALESCE(SUM(p.bytes), 0) AS bytes,
                   COALESCE(SUM(f.state IN ('watched', 'dismissed')), 0)
                       AS undecided
            FROM pc_cache p JOIN feed f ON f.video_id = p.video_id
            WHERE p.status = 'cached'
            """
        ).fetchone()
        return dict(row)


class Refresher:
    """Обходит каналы и забирает новые ролики из RSS.

    Запросы идут по одному с паузой: сервер не похож на робота, а сотня
    каналов всё равно обходится за пару минут.
    """

    def __init__(self, feed: Feed, *, interval: float, pause: float):
        self.feed = feed
        self.interval = interval
        self.pause = pause
        self._lock = asyncio.Lock()
        self._task: asyncio.Task | None = None

    @property
    def running(self) -> bool:
        return self._lock.locked()

    async def run_once(self, *, force: bool = False) -> dict:
        """Проверяет каналы, которым пора (force — все подряд)."""
        stats = {"checked": 0, "new": 0, "errors": 0}
        async with self._lock:
            channels = self.feed.due_channels(self.interval, force=force)
            if not channels:
                return stats
            timeout = aiohttp.ClientTimeout(total=30)
            async with aiohttp.ClientSession(timeout=timeout) as session:
                for n, channel_id in enumerate(channels):
                    if n:
                        await asyncio.sleep(self.pause)
                    try:
                        result = await rss.fetch(session, channel_id)
                    except rss.FeedError as exc:
                        self.feed.record_check(channel_id, error=str(exc))
                        stats["errors"] += 1
                        log.info("RSS канала %s: %s", channel_id, exc)
                    else:
                        stats["new"] += self.feed.add_entries(result.entries)
                        self.feed.record_check(channel_id, title=result.title)
                    stats["checked"] += 1
        return stats

    async def _run_logged(self, *, force: bool) -> None:
        try:
            stats = await self.run_once(force=force)
        except Exception:
            log.exception("обновление ленты упало")
            return
        if stats["checked"]:
            log.info("лента: проверено каналов %d, новых роликов %d, ошибок %d",
                     stats["checked"], stats["new"], stats["errors"])

    async def loop(self, period: float = 30) -> None:
        """Раз в period секунд проверяет каналы, которым подошёл срок."""
        while True:
            await self._run_logged(force=False)
            await asyncio.sleep(period)

    def trigger(self) -> bool:
        """Внеочередной обход всех каналов в фоне — для «потянуть, чтобы
        обновить». False — обход уже идёт."""
        if self.running:
            return False
        self._task = asyncio.get_running_loop().create_task(
            self._run_logged(force=True)
        )
        return True
