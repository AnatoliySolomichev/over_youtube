"""Разбор выгрузки Google Takeout: подписки и история просмотров.

Папки в архиве названы на языке аккаунта: «YouTube и YouTube Music/
подписки/подписки.csv» или «…/subscriptions/subscriptions.csv». Поэтому
нужные файлы узнаются по содержимому, а не по именам.
"""

from __future__ import annotations

import csv
import html
import io
import json
import re
import tarfile
import zipfile
from collections.abc import Iterable, Iterator
from dataclasses import dataclass, field
from datetime import datetime
from pathlib import Path

from . import links

# Крупнее не читаем: в выгрузку могли попасть собственные ролики.
_MAX_FILE_BYTES = 256 * 1024**2
_SUFFIXES = (".csv", ".json", ".html")

# Блок одного события в HTML-истории.
_HTML_BLOCK = 'class="outer-cell'
_WATCH_HREF_RE = re.compile(
    r'href="(https?://(?:www\.|m\.)?youtube\.com/watch\?v=[^"]+)"'
)
# Просмотренная реклама тоже попадает в историю — с пометкой «From Google
# Ads», по-русски «Из рекламы Google». В русской выгрузке её много: 15 тысяч
# из 100 в истории просмотров и все «просмотры» в истории поиска.
_AD_MARKERS = ("Google Ads", "рекламы Google", "Google Реклам")


@dataclass
class Takeout:
    subscriptions: dict[str, str] = field(default_factory=dict)      # id → название
    watched: dict[str, float | None] = field(default_factory=dict)   # id → когда
    files: list[str] = field(default_factory=list)                   # что откуда

    def add_watched(self, found: dict[str, float | None]) -> None:
        """Сливает историю; у ролика остаётся последний просмотр."""
        for video_id, ts in found.items():
            old = self.watched.get(video_id)
            if old is None or (ts is not None and ts > old):
                self.watched[video_id] = ts


def _iso(text: object) -> float | None:
    if not isinstance(text, str) or not text:
        return None
    try:
        return datetime.fromisoformat(text).timestamp()
    except ValueError:
        return None


def parse_subscriptions_csv(text: str) -> dict[str, str]:
    """subscriptions.csv: «Channel Id,Channel Url,Channel Title» или те же
    колонки по-русски. Заголовок отсеивается сам: в нём нет id канала.

    Вторая колонка обязана быть ссылкой на канал — иначе за подписки
    сошли бы другие таблицы выгрузки, где в начале строки тоже id канала
    (например, твоего собственного).
    """
    found: dict[str, str] = {}
    for row in csv.reader(io.StringIO(text)):
        if len(row) < 2 or "youtube.com/channel/" not in row[1]:
            continue
        channel_id = links.channel_id(row[0])
        if channel_id:
            found[channel_id] = row[2].strip() if len(row) > 2 else ""
    return found


def _is_ad(details: object) -> bool:
    """В JSON пометка лежит в details отдельным полем, поэтому здесь можно
    искать шире, без учёта регистра и порядка слов."""
    if not isinstance(details, list):
        return False
    return any(
        isinstance(d, dict) and (
            "google ads" in str(d.get("name", "")).lower()
            or "реклам" in str(d.get("name", "")).lower()
        )
        for d in details
    )


def parse_history_json(text: str) -> dict[str, float | None]:
    """watch-history.json — список событий «посмотрел ролик» со временем."""
    try:
        data = json.loads(text)
    except json.JSONDecodeError:
        return {}
    if not isinstance(data, list):
        return {}

    result = Takeout()
    for event in data:
        if not isinstance(event, dict) or _is_ad(event.get("details")):
            continue
        video_id = links.video_id(str(event.get("titleUrl") or ""))
        if video_id:
            result.add_watched({video_id: _iso(event.get("time"))})
    return result.watched


def parse_history_html(text: str) -> dict[str, float | None]:
    """watch-history.html — то же, что JSON, только страницей.

    Дата здесь написана словами на языке аккаунта, поэтому берутся только
    сами ролики. Время просмотра для отметок не нужно; если оно важно,
    выбирай в Takeout формат JSON.
    """
    found: dict[str, float | None] = {}
    for block in text.split(_HTML_BLOCK)[1:]:
        if any(m in block for m in _AD_MARKERS):
            continue
        href = _WATCH_HREF_RE.search(block)
        if href:
            video_id = links.video_id(html.unescape(href.group(1)))
            if video_id:
                found.setdefault(video_id, None)
    return found


def _members(path: Path) -> Iterator[tuple[str, bytes]]:
    """Файлы-кандидаты из zip, tgz, папки или одиночного файла."""
    def wanted(name: str, size: int) -> bool:
        return name.lower().endswith(_SUFFIXES) and size <= _MAX_FILE_BYTES

    if path.is_dir():
        for p in sorted(path.rglob("*")):
            if p.is_file() and wanted(p.name, p.stat().st_size):
                yield str(p), p.read_bytes()
    elif zipfile.is_zipfile(path):
        with zipfile.ZipFile(path) as zf:
            for info in zf.infolist():
                if not info.is_dir() and wanted(info.filename, info.file_size):
                    yield f"{path.name}: {info.filename}", zf.read(info)
    elif tarfile.is_tarfile(path):
        with tarfile.open(path) as tf:
            for member in tf:
                if member.isfile() and wanted(member.name, member.size):
                    fh = tf.extractfile(member)
                    if fh is not None:
                        yield f"{path.name}: {member.name}", fh.read()
    elif wanted(path.name, path.stat().st_size):
        yield str(path), path.read_bytes()


def load(paths: Iterable[Path]) -> Takeout:
    """Собирает подписки и историю из всех переданных архивов и файлов.

    Takeout иногда режет выгрузку на несколько zip — их можно передать
    вместе.
    """
    result = Takeout()
    for path in paths:
        for name, raw in _members(Path(path)):
            text = raw.decode("utf-8-sig", errors="replace")
            suffix = name.lower().rsplit(".", 1)[-1]
            if suffix == "csv":
                subs = parse_subscriptions_csv(text)
                if subs:
                    result.subscriptions.update(subs)
                    result.files.append(f"{name} — подписок: {len(subs)}")
                continue
            watched = (parse_history_json(text) if suffix == "json"
                       else parse_history_html(text))
            if watched:
                result.add_watched(watched)
                result.files.append(f"{name} — роликов в истории: {len(watched)}")
    return result
