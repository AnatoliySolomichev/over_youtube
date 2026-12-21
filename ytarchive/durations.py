"""Длительность роликов ленты.

RSS каналов её не отдаёт, а без неё в ленте не видно, что ролик идёт три
часа. Берём со страницы канала — вкладки «Видео», а чего там нет, со
вкладки «Трансляции». yt-dlp разбирает её без плеера, поэтому серверу
в дата-центре YouTube её отдаёт (проверено 21.12.2026: меньше секунды на
канал), и одна страница — это длительности 30 последних роликов разом.
"""

from __future__ import annotations

import asyncio
import logging
import time
from collections import defaultdict
from collections.abc import Callable

from .feed import Feed

log = logging.getLogger(__name__)

TABS = ("videos", "streams")
# Ролика на странице нет: премьера или трансляция ещё не прошла, ролик
# слишком старый. Пробуем ещё через 6, 12, 18 часов — и бросаем.
RETRY_SECONDS = 6 * 3600
MAX_TRIES = 4


class _QuietLogger:
    def debug(self, msg: str) -> None:
        pass

    def info(self, msg: str) -> None:
        pass

    def warning(self, msg: str) -> None:
        log.debug("yt-dlp: %s", msg)

    def error(self, msg: str) -> None:
        log.debug("yt-dlp: %s", msg)


def channel_durations(channel_id: str, tab: str, limit: int = 30) -> dict[str, int]:
    """Длительности последних роликов вкладки канала: {id: секунды}."""
    from yt_dlp import YoutubeDL

    options = {
        "extract_flat": "in_playlist",
        "playlistend": limit,
        "skip_download": True,
        "quiet": True,
        "no_warnings": True,
        "logger": _QuietLogger(),
    }
    with YoutubeDL(options) as ydl:
        info = ydl.extract_info(
            f"https://www.youtube.com/channel/{channel_id}/{tab}", download=False
        )
    found: dict[str, int] = {}
    for entry in (info or {}).get("entries") or []:
        video_id, duration = entry.get("id"), entry.get("duration")
        if video_id and isinstance(duration, (int, float)) and duration > 0:
            found[video_id] = int(duration)
    return found


Fetch = Callable[[str, str], "dict[str, int]"]


class Durations:
    """Дописывает длительности роликам ленты: по странице на канал, каналы
    по одному с паузой — рядом идёт обход RSS, и YouTube не должен видеть
    в сервере робота."""

    def __init__(self, feed: Feed, *, pause: float = 2.0,
                 fetch: Fetch = channel_durations):
        self.feed = feed
        self.pause = pause
        self.fetch = fetch
        # Ролики, которых на странице канала не нашлось: id → (попыток, когда).
        self._misses: dict[str, tuple[int, float]] = {}

    def _due(self, video_id: str, now: float) -> bool:
        tries, at = self._misses.get(video_id, (0, 0.0))
        return tries < MAX_TRIES and now - at >= RETRY_SECONDS * tries

    async def fill_once(self) -> int:
        """Один проход. Возвращает, скольким роликам дописали длительность."""
        now = time.time()
        missing = self.feed.missing_durations()
        known = {video_id for video_id, _ in missing}
        # Узнанные и ушедшие из ленты забываем.
        self._misses = {v: m for v, m in self._misses.items() if v in known}

        by_channel: dict[str, set[str]] = defaultdict(set)
        for video_id, channel_id in missing:
            if self._due(video_id, now):
                by_channel[channel_id].add(video_id)

        filled = 0
        for n, (channel_id, wanted) in enumerate(by_channel.items()):
            if n:
                await asyncio.sleep(self.pause)
            for tab in TABS:
                try:
                    found = await asyncio.to_thread(self.fetch, channel_id, tab)
                except Exception as exc:
                    # У канала без трансляций вкладки «Трансляции» нет — это тоже сюда.
                    log.debug("длительности %s/%s: %s", channel_id, tab, exc)
                    found = {}
                filled += self.feed.set_durations(found)
                wanted -= found.keys()
                if not wanted:
                    break
            for video_id in wanted:
                tries, _ = self._misses.get(video_id, (0, 0.0))
                self._misses[video_id] = (tries + 1, time.time())
        return filled

    async def loop(self, period: float = 60) -> None:
        """Раз в period секунд — новые ролики приходят с обходом RSS."""
        while True:
            try:
                filled = await self.fill_once()
                if filled:
                    log.info("лента: узнали длительность %d роликов", filled)
            except Exception:
                log.exception("длительности роликов: проход упал")
            await asyncio.sleep(period)
