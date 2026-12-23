"""HTTP API для приложения на телефоне: лента, отметки, подписки.

Работает в процессе hub и пускает по токену: [hub].app_token — телефон,
[hub].token — домашний ПК, ему можно всё. Сам hub слушает только
127.0.0.1; в интернет API выводит nginx с HTTPS, и только пути /api/
(пример — deploy/nginx.conf.example).

    GET    /api/feed?shorts=1            лента сверху вниз
    POST   /api/feed                     добавить ролик {video_id | url, title, …}
    POST   /api/feed/mark-older          {video_id, state, inclusive}
    POST   /api/feed/{id}/state          {state: new|started|watched|dismissed}
    POST   /api/feed/{id}/position       {position, duration}
    POST   /api/feed/{id}/move           {} — в самый верх, {up: N}, {above: id}
    POST   /api/feed/{id}/archive        {comment, profile} — в архив; из ленты не уходит
    POST   /api/feed/{id}/archive/retry  не скачавшееся — снова в очередь ПК, тем же
                                         заданием; заметка не трогается → {retried}
    GET    /api/feed/{id}/note           заметка: текст с #тегами для правки
    POST   /api/feed/{id}/note           {comment} — поправить; правка доедет до notes.md
    POST   /api/feed/{id}/cache/delete   стереть копию с домашнего ПК
    GET    /api/history?limit=100        недавно просмотренное, сперва свежее
    GET    /api/cache                    что лежит на ПК; сперва ждущее решения,
                                         и сам ПК: на связи ли, адрес дома
    GET    /api/channels                 подписки
    POST   /api/channels                 {channel_id | url, title}
    DELETE /api/channels/{channel_id}
    POST   /api/import                   {subscriptions: [...], watched: [...]}
    POST   /api/refresh                  внеочередной обход каналов
    GET    /api/meta                     профили качества для архива
    GET    /api/archive?limit=100&q=…    задания архива, ПК и его диск, предупреждения;
                                         q — ссылка или слова: поиск по всему архиву
    POST   /api/archive/backup           поручить ПК перенос на внешний диск
    GET    /api/someday                  «Посмотреть когда-нибудь», сперва свежее
    POST   /api/someday                  {video_id, title, …} — отложить туда
    GET    /api/tags                     реестр тегов, сперва частые, и похожие пары
    POST   /api/tags                     {text: "#а #б"} или {tags: [...]} — завести
    POST   /api/tags/merge               {from, into} — слить или переименовать
    DELETE /api/tags/{tag}               убрать из подсказок; у роликов тег остаётся

У роликов в ответах есть archive: последнее задание архива — pending (ждёт
ПК), running (качается), done, failed, skipped; null — в архив не отправлен.
"""

from __future__ import annotations

import hmac
import math
import time
from collections.abc import Awaitable, Callable, Iterable

from aiohttp import web

from . import links
from . import tags as tagmod
from .feed import Feed, NotFound, Refresher

Handler = Callable[[web.Request], Awaitable[web.StreamResponse]]


def _error(status: int, message: str) -> web.Response:
    return web.json_response({"error": message}, status=status)


def _flag(value: object, default: bool) -> bool:
    if value is None:
        return default
    if isinstance(value, bool):
        return value
    return str(value).strip().lower() in {"1", "true", "yes", "on"}


def _number(value: object, name: str) -> float:
    if isinstance(value, bool) or not isinstance(value, (int, float, str)):
        raise ValueError(f"{name}: нужно число")
    try:
        number = float(value)
    except ValueError:
        raise ValueError(f"{name}: нужно число") from None
    if not math.isfinite(number):
        raise ValueError(f"{name}: нужно конечное число")
    return number


def _optional_int(value: object, name: str) -> int | None:
    return None if value is None else int(_number(value, name))


async def _body(request: web.Request) -> dict:
    if not request.can_read_body:
        return {}
    data = await request.json()
    if not isinstance(data, dict):
        raise ValueError("ожидается JSON-объект")
    return data


Lookup = Callable[[str], Awaitable["tuple[str, str] | None"]]
Archive = Callable[[str, str, "str | None"], Awaitable[dict]]
EditNote = Callable[[str, str], Awaitable[dict]]
PcStatus = Callable[[], dict]
Overview = Callable[[int, "str | None"], dict]
Backup = Callable[[], dict]


def editable_comment(note: dict | None) -> str:
    """Заметка в том виде, в каком её правят: текст с #тегами. Заметка из
    Telegram хранится целым сообщением — ссылку на ролик убираем. Нет
    исходного текста — собираем из комментария и тегов."""
    if not note:
        return ""
    raw = links.strip_video_links(note.get("raw") or "")
    if raw:
        return raw
    tags = " ".join(f"#{t}" for t in note.get("tags") or [])
    return "\n".join(part for part in (note.get("text") or "", tags) if part)


class AppApi:
    def __init__(self, feed: Feed, tokens: Iterable[str],
                 refresher: Refresher | None = None,
                 lookup: Lookup | None = None,
                 archive: Archive | None = None,
                 meta: dict | None = None,
                 pc_status: PcStatus | None = None,
                 db=None,
                 edit_note: EditNote | None = None,
                 overview: Overview | None = None,
                 backup: Backup | None = None):
        """lookup(video_id) → (название, канал) — для роликов, добавленных
        по ссылке без названия (в hub это rss.lookup_video).
        archive(video_id, комментарий, профиль) — ставит ролик в очередь
        архива с заметкой; meta — профили качества;
        pc_status() — домашний ПК: на связи ли и как достучаться до него
        дома по Wi-Fi; db — база hub (Database) с реестром тегов и очередью
        архива. edit_note(video_id, текст) — поправить заметку, как hub
        разбирает теги; overview(limit) — задания архива и ПК для приложения;
        backup() — поручить ПК перенос на внешний диск."""
        self.feed = feed
        self._tokens = [t.encode() for t in tokens if t]
        self.refresher = refresher
        self.lookup = lookup
        self.archive = archive
        self.meta = meta or {}
        self.pc_status = pc_status
        self.db = db
        self.edit_note = edit_note
        self.overview = overview
        self.backup = backup

    def routes(self) -> list[web.RouteDef]:
        g = self._guarded
        return [
            web.get("/api/feed", g(self.get_feed)),
            web.post("/api/feed", g(self.add_video)),
            web.post("/api/feed/mark-older", g(self.mark_older)),
            web.post("/api/feed/{video_id}/state", g(self.set_state)),
            web.post("/api/feed/{video_id}/position", g(self.set_position)),
            web.post("/api/feed/{video_id}/move", g(self.move)),
            web.post("/api/feed/{video_id}/archive", g(self.to_archive)),
            web.post("/api/feed/{video_id}/archive/retry", g(self.retry_archive)),
            web.get("/api/feed/{video_id}/note", g(self.get_note)),
            web.post("/api/feed/{video_id}/note", g(self.set_note)),
            web.post("/api/feed/{video_id}/cache/delete", g(self.cache_delete)),
            web.get("/api/cache", g(self.get_cache)),
            web.get("/api/history", g(self.get_history)),
            web.get("/api/someday", g(self.get_someday)),
            web.post("/api/someday", g(self.add_someday)),
            web.get("/api/tags", g(self.get_tags)),
            web.post("/api/tags", g(self.add_tags)),
            web.post("/api/tags/merge", g(self.merge_tags)),
            web.delete("/api/tags/{tag}", g(self.delete_tag)),
            web.get("/api/meta", g(self.get_meta)),
            web.get("/api/archive", g(self.get_archive)),
            web.post("/api/archive/backup", g(self.start_backup)),
            web.get("/api/channels", g(self.get_channels)),
            web.post("/api/channels", g(self.subscribe)),
            web.delete("/api/channels/{channel_id}", g(self.unsubscribe)),
            web.post("/api/import", g(self.import_data)),
            web.post("/api/refresh", g(self.refresh)),
        ]

    # --- доступ -------------------------------------------------------

    def _authorized(self, request: web.Request) -> bool:
        header = request.headers.get("Authorization", "")
        if not header.startswith("Bearer "):
            return False
        given = header.removeprefix("Bearer ").encode()
        # compare_digest — чтобы токен нельзя было подобрать по времени ответа.
        return any(hmac.compare_digest(given, token) for token in self._tokens)

    def _guarded(self, handler: Handler) -> Handler:
        async def wrapped(request: web.Request) -> web.StreamResponse:
            if not self._authorized(request):
                return _error(401, "unauthorized")
            try:
                return await handler(request)
            except NotFound as exc:
                return _error(404, str(exc))
            except ValueError as exc:  # сюда же попадает кривой JSON
                return _error(400, str(exc))
        return wrapped

    def _with_archive(self, items: list[dict]) -> list[dict]:
        """Отметка «в архиве» у каждого ролика: последнее задание архива."""
        status = self.db.archive_status() if self.db is not None else {}
        for item in items:
            task = status.get(item["video_id"])
            item["archive"] = task["status"] if task else None
            item["archive_profile"] = task["profile"] if task else None
            item["archive_error"] = task["error"] if task else None
        return items

    def _one(self, item: dict) -> dict:
        return self._with_archive([item])[0]

    # --- лента --------------------------------------------------------

    async def get_feed(self, request: web.Request) -> web.Response:
        items = self._with_archive(
            self.feed.items(shorts=_flag(request.query.get("shorts"), True)))
        return web.json_response({
            "items": items,
            "count": len(items),
            "refreshing": bool(self.refresher and self.refresher.running),
            "server_time": time.time(),
        })

    async def add_video(self, request: web.Request) -> web.Response:
        body = await _body(request)
        video_id = str(body.get("video_id") or "") or (
            links.video_id(str(body.get("url") or "")) or ""
        )
        published = body.get("published_at")
        title = str(body.get("title") or "")
        channel_title = str(body.get("channel_title") or "")
        # «Поделиться» из YouTube присылает только ссылку — название узнаём сами.
        if not title and self.lookup and links.is_video_id(video_id):
            found = await self.lookup(video_id)
            if found:
                title, channel_title = found[0], channel_title or found[1]
        item = self.feed.add_video(
            video_id,
            title=title,
            channel_id=str(body.get("channel_id") or ""),
            channel_title=channel_title,
            published_at=(None if published is None
                          else _number(published, "published_at")),
            duration=_optional_int(body.get("duration"), "duration"),
            is_short=_flag(body.get("is_short"), False),
        )
        return web.json_response(self._one(item))

    async def set_state(self, request: web.Request) -> web.Response:
        body = await _body(request)
        item = self.feed.set_state(
            request.match_info["video_id"], str(body.get("state") or "")
        )
        if item is None:
            raise NotFound("этого ролика нет в ленте")
        return web.json_response(self._one(item))

    async def set_position(self, request: web.Request) -> web.Response:
        body = await _body(request)
        item = self.feed.set_position(
            request.match_info["video_id"],
            _number(body.get("position"), "position"),
            _optional_int(body.get("duration"), "duration"),
        )
        if item is None:
            raise NotFound("этого ролика нет в ленте")
        return web.json_response(item)

    async def move(self, request: web.Request) -> web.Response:
        body = await _body(request)
        above = body.get("above")
        item = self.feed.move(
            request.match_info["video_id"],
            up=_optional_int(body.get("up"), "up"),
            above=None if above is None else str(above),
            shorts=_flag(body.get("shorts"), True),
        )
        return web.json_response(item)

    async def mark_older(self, request: web.Request) -> web.Response:
        body = await _body(request)
        marked = self.feed.mark_older(
            str(body.get("video_id") or ""),
            state=str(body.get("state") or "watched"),
            inclusive=_flag(body.get("inclusive"), False),
        )
        return web.json_response({"marked": marked})

    # --- архив и лента на ПК ------------------------------------------

    async def to_archive(self, request: web.Request) -> web.Response:
        if self.archive is None:
            return _error(503, "архив из приложения не подключён")
        body = await _body(request)
        video_id = request.match_info["video_id"]
        if self.feed.get(video_id) is None:
            # Ролик не из ленты — например, из похожих: заводим его сразу
            # в истории, в ленту он не встаёт.
            if not links.is_video_id(video_id) or not body.get("title"):
                raise NotFound("этого ролика нет в ленте")
            self.feed.add_archived(video_id, **self._video_fields(body))
        profile = body.get("profile")
        item = await self.archive(
            video_id,
            str(body.get("comment") or ""),
            None if profile is None else str(profile),
        )
        return web.json_response(self._one(item))

    async def retry_archive(self, request: web.Request) -> web.Response:
        """«Повторить» на экране «Архив»: ролик, который не скачался, — снова
        в очередь ПК. retried = false — повторять нечего (ждёт, качается,
        уже скачан)."""
        db = self._registry()
        video_id = request.match_info["video_id"]
        return web.json_response({"video_id": video_id, "retried": db.retry_task(video_id)})

    async def get_note(self, request: web.Request) -> web.Response:
        db = self._registry()
        video_id = request.match_info["video_id"]
        note = db.note(video_id)
        return web.json_response({
            "video_id": video_id,
            "comment": editable_comment(note),
            "tags": note["tags"] if note else [],
            "updated_at": note["updated_at"] if note else None,
        })

    async def set_note(self, request: web.Request) -> web.Response:
        if self.edit_note is None:
            return _error(503, "правка заметок не подключена")
        body = await _body(request)
        video_id = request.match_info["video_id"]
        if not links.is_video_id(video_id):
            raise ValueError(f"не похоже на id ролика: {video_id!r}")
        note = await self.edit_note(video_id, str(body.get("comment") or ""))
        return web.json_response({
            "video_id": video_id,
            "comment": editable_comment(note),
            "tags": note["tags"] if note else [],
            "updated_at": note["updated_at"] if note else None,
        })

    async def cache_delete(self, request: web.Request) -> web.Response:
        item = self.feed.request_cache_delete(request.match_info["video_id"])
        if item is None:
            raise NotFound("на ПК этого ролика нет")
        return web.json_response(self._one(item))

    async def get_cache(self, _request: web.Request) -> web.Response:
        body = {"items": self._with_archive(self.feed.cached_items()),
                **self.feed.cache_summary()}
        if self.pc_status is not None:
            body["pc"] = self.pc_status()
        return web.json_response(body)

    async def get_history(self, request: web.Request) -> web.Response:
        limit = int(_number(request.query.get("limit", 100), "limit"))
        return web.json_response({"items": self._with_archive(self.feed.history(limit))})

    async def get_meta(self, _request: web.Request) -> web.Response:
        return web.json_response(self.meta)

    async def get_archive(self, request: web.Request) -> web.Response:
        if self.overview is None:
            return _error(503, "архив не подключён")
        limit = max(1, min(int(_number(request.query.get("limit", 100), "limit")), 500))
        return web.json_response(self.overview(limit, request.query.get("q") or None))

    async def start_backup(self, _request: web.Request) -> web.Response:
        if self.backup is None:
            return _error(503, "архив не подключён")
        return web.json_response(self.backup())

    # --- «Посмотреть когда-нибудь» -------------------------------------

    @staticmethod
    def _video_fields(body: dict) -> dict:
        published = body.get("published_at")
        return {
            "title": str(body.get("title") or ""),
            "channel_id": str(body.get("channel_id") or ""),
            "channel_title": str(body.get("channel_title") or ""),
            "published_at": None if published is None else _number(published, "published_at"),
            "duration": _optional_int(body.get("duration"), "duration"),
            "is_short": _flag(body.get("is_short"), False),
        }

    async def get_someday(self, _request: web.Request) -> web.Response:
        items = self._with_archive(self.feed.someday())
        return web.json_response({"items": items, "count": len(items)})

    async def add_someday(self, request: web.Request) -> web.Response:
        body = await _body(request)
        video_id = str(body.get("video_id") or "") or (
            links.video_id(str(body.get("url") or "")) or "")
        return web.json_response(
            self._one(self.feed.to_someday(video_id, **self._video_fields(body))))

    # --- теги ------------------------------------------------------------

    def _registry(self):
        if self.db is None:
            raise web.HTTPServiceUnavailable(text="реестр тегов не подключён")
        return self.db

    async def get_tags(self, _request: web.Request) -> web.Response:
        rows = self._registry().tag_registry()
        tags = [{"tag": r["tag"], "uses": r["uses"] or 0} for r in rows]
        similar = tagmod.similar_pairs([t["tag"] for t in tags])
        return web.json_response({
            "tags": tags,
            "similar": [{"a": a, "b": b} for a, b in similar],
        })

    async def add_tags(self, request: web.Request) -> web.Response:
        db = self._registry()
        body = await _body(request)
        raw = tagmod.extract(str(body.get("text") or ""))
        raw += [tagmod.normalize(str(t)) for t in body.get("tags") or []]
        found = list(dict.fromkeys(db.resolve_alias(t) for t in raw if t))
        return web.json_response({"added": db.add_tags(found), "tags": found})

    async def merge_tags(self, request: web.Request) -> web.Response:
        db = self._registry()
        body = await _body(request)
        old = tagmod.normalize(str(body.get("from") or ""))
        new = tagmod.normalize(str(body.get("into") or ""))
        try:
            videos = db.merge_tag(old, new)
        except LookupError as exc:
            raise NotFound(str(exc)) from None
        return web.json_response({"from": old, "into": new, "videos": videos})

    async def delete_tag(self, request: web.Request) -> web.Response:
        db = self._registry()
        try:
            videos = db.delete_tag(tagmod.normalize(request.match_info["tag"]))
        except LookupError as exc:
            raise NotFound(str(exc)) from None
        # videos > 0 — тег спрятан, у этих роликов он остался.
        return web.json_response({"ok": True, "videos": videos})

    # --- подписки -----------------------------------------------------

    async def get_channels(self, _request: web.Request) -> web.Response:
        return web.json_response({"channels": self.feed.channels()})

    async def subscribe(self, request: web.Request) -> web.Response:
        body = await _body(request)
        channel_id = links.channel_id(
            str(body.get("channel_id") or body.get("url") or "")
        )
        if not channel_id:
            raise ValueError(
                "нужен id канала (UC…) или ссылка youtube.com/channel/UC…"
            )
        added = self.feed.subscribe(
            channel_id, str(body.get("title") or ""), source="app"
        )
        return web.json_response({"channel_id": channel_id, "added": added})

    async def unsubscribe(self, request: web.Request) -> web.Response:
        if not self.feed.unsubscribe(request.match_info["channel_id"]):
            raise NotFound("такой подписки нет")
        return web.json_response({"ok": True})

    async def import_data(self, request: web.Request) -> web.Response:
        body = await _body(request)
        subscriptions = [
            (str(s.get("channel_id") or ""), str(s.get("title") or ""))
            for s in body.get("subscriptions") or [] if isinstance(s, dict)
        ]
        watched = [
            (str(w.get("video_id") or ""),
             None if w.get("watched_at") is None
             else _number(w.get("watched_at"), "watched_at"))
            for w in body.get("watched") or [] if isinstance(w, dict)
        ]
        result = self.feed.import_data(
            subscriptions, watched, source=str(body.get("source") or "takeout")
        )
        return web.json_response(result)

    async def refresh(self, _request: web.Request) -> web.Response:
        if self.refresher is None:
            return _error(503, "обход каналов не запущен")
        started = self.refresher.trigger()
        return web.json_response({"started": started})
