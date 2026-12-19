"""RSS каналов YouTube: откуда лента узнаёт о новых роликах.

У каждого канала есть Atom-лента с 15 последними роликами:
https://www.youtube.com/feeds/videos.xml?channel_id=UC…
Она открыта без ключей и, в отличие от страниц YouTube, отвечает и
серверу в дата-центре. В 2026 году она иногда отдаёт 404 на живой канал,
поэтому любую ошибку считаем временной и пробуем позже.
"""

from __future__ import annotations

import xml.etree.ElementTree as ET
from dataclasses import dataclass, field
from datetime import datetime

import aiohttp

FEED_URL = "https://www.youtube.com/feeds/videos.xml?channel_id={}"
OEMBED_URL = ("https://www.youtube.com/oembed?format=json"
              "&url=https://www.youtube.com/watch?v={}")

_NS = {
    "atom": "http://www.w3.org/2005/Atom",
    "yt": "http://www.youtube.com/xml/schemas/2015",
}


@dataclass(frozen=True)
class Entry:
    video_id: str
    channel_id: str
    channel_title: str
    title: str
    published_at: float
    # Shorts в RSS отличаются только ссылкой: /shorts/<id> вместо /watch.
    is_short: bool


@dataclass
class ChannelFeed:
    title: str
    entries: list[Entry] = field(default_factory=list)


class FeedError(Exception):
    """Ленту получить не удалось. status — HTTP-код, если ответ был."""

    def __init__(self, message: str, status: int | None = None):
        super().__init__(message)
        self.status = status


def _timestamp(text: str | None) -> float:
    if not text:
        return 0.0
    try:
        return datetime.fromisoformat(text).timestamp()
    except ValueError:
        return 0.0


def parse(xml: str | bytes) -> ChannelFeed:
    root = ET.fromstring(xml)
    channel_title = root.findtext("atom:title", "", _NS)
    entries = []
    for node in root.findall("atom:entry", _NS):
        video_id = node.findtext("yt:videoId", "", _NS)
        if not video_id:
            continue
        link = next(
            (ln.get("href", "") for ln in node.findall("atom:link", _NS)
             if ln.get("rel") == "alternate"),
            "",
        )
        entries.append(Entry(
            video_id=video_id,
            channel_id=node.findtext("yt:channelId", "", _NS),
            channel_title=(node.findtext("atom:author/atom:name", "", _NS)
                           or channel_title),
            title=node.findtext("atom:title", "", _NS),
            published_at=_timestamp(node.findtext("atom:published", None, _NS)),
            is_short="/shorts/" in link,
        ))
    return ChannelFeed(title=channel_title, entries=entries)


async def fetch(session: aiohttp.ClientSession, channel_id: str) -> ChannelFeed:
    try:
        async with session.get(FEED_URL.format(channel_id)) as resp:
            if resp.status != 200:
                raise FeedError(f"HTTP {resp.status}", resp.status)
            body = await resp.read()
    except aiohttp.ClientError as exc:
        raise FeedError(f"{type(exc).__name__}: {exc}") from exc
    except TimeoutError as exc:
        raise FeedError("таймаут") from exc

    try:
        return parse(body)
    except ET.ParseError as exc:
        raise FeedError(f"не разобрать XML: {exc}") from exc


async def lookup_video(video_id: str) -> tuple[str, str] | None:
    """Название ролика и имя канала через oEmbed — для добавленных вручную:
    их нет в RSS подписок. oEmbed, как и RSS, отвечает серверу в дата-центре.
    None — не вышло: ролик скрыт, удалён или YouTube не ответил.
    """
    timeout = aiohttp.ClientTimeout(total=10)
    try:
        async with aiohttp.ClientSession(timeout=timeout) as session:
            async with session.get(OEMBED_URL.format(video_id)) as resp:
                if resp.status != 200:
                    return None
                data = await resp.json(content_type=None)
    except (aiohttp.ClientError, TimeoutError, ValueError):
        return None
    if not isinstance(data, dict):
        return None
    return str(data.get("title") or ""), str(data.get("author_name") or "")
