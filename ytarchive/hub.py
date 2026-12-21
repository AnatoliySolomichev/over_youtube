"""Сервер: всегда живой пульт.

Живёт на арендованном сервере и ничего не качает. Держит ленту подписок,
заметки с тегами — со всеми правками — и очередь архива, пока домашний ПК
не включится. Приложение на телефоне ходит к нему по HTTPS (api.py).

Домашний ПК приходит сам по HTTP и спрашивает: «что качать?». Наружу
сервер ничего не инициирует, поэтому дома не нужно открывать порты —
достаточно исходящего соединения или SSH-туннеля.

До 21.12.2026 пультом был ещё и Telegram-бот: ссылки в канал, кнопки
качества, сообщения о скачанном. Теперь всё это в приложении: «В архив»,
правка заметки, а что скачалось и что нет — GET /api/archive.
"""

from __future__ import annotations

import asyncio
import json
import logging
import secrets
import time

from aiohttp import web

from . import api as apimod
from . import links, rss, storage, tags as tagmod
from .config import Config
from .db import Database
from .durations import Durations
from .feed import Feed, Refresher

log = logging.getLogger(__name__)

# Через сколько считать взятое агентом задание брошенным и вернуть в очередь.
STALE_TASK_SECONDS = 6 * 3600

# Сколько агент ждёт ответа на длинный опрос «что стереть с ПК». Меньше
# минуты, чтобы обрыв SSH-туннеля замечался быстро.
DELETIONS_WAIT_SECONDS = 50

# ПК считается на связи, если обращался к серверу не раньше этого.
AGENT_ONLINE_SECONDS = 90

# Сколько дней приложение напоминает о том, что не скачалось.
FAILED_NOTICE_DAYS = 14


class Hub:
    def __init__(self, cfg: Config):
        if not cfg.hub.token:
            raise ValueError(
                "Не заполнен [hub].token — без него агент не сможет "
                "подтвердить, что это он"
            )

        self.cfg = cfg
        self.db = Database(cfg.db_path)
        # Лента подписок для приложения — в той же базе, что очередь архива.
        self.feed = Feed(self.db.conn)
        self.refresher = Refresher(
            self.feed,
            interval=cfg.feed.refresh_minutes * 60,
            pause=cfg.feed.request_pause_seconds,
        )
        # Длительности роликов: RSS их не знает, берём со страниц каналов.
        self.durations = Durations(
            self.feed, pause=max(2.0, cfg.feed.request_pause_seconds * 2)
        )

        # Когда агент последний раз обращался и сколько его длинных опросов
        # сейчас открыто: пока хоть один открыт, ПК точно на связи.
        self._agent_contact = 0.0
        self._agent_waiting = 0

    # --- HTTP для домашнего ПК ----------------------------------------

    def _authorized(self, request: web.Request) -> bool:
        header = request.headers.get("Authorization", "")
        return header == f"Bearer {self.cfg.hub.token}"

    async def _guard(self, request: web.Request) -> web.Response | None:
        if not self._authorized(request):
            return web.json_response({"error": "unauthorized"}, status=401)
        self._agent_contact = time.time()
        return None

    async def handle_tasks(self, request: web.Request) -> web.Response:
        if denied := await self._guard(request):
            return denied

        # Задания, брошенные выключенным посреди работы ПК, возвращаем в строй,
        # а не скачавшиеся из-за 403 или 429 — повторяем через несколько часов.
        self.db.requeue_stale(STALE_TASK_SECONDS)
        self.db.retry_failed()

        limit = int(request.query.get("limit", 5))
        tasks = self.db.claim_tasks(
            limit, choice_window=self.cfg.hub.choice_window_seconds
        )
        return web.json_response({
            "tasks": tasks,
            "commands": self.db.take_commands(),
            # Правки заметок к тому, что ПК уже забрал: он перепишет notes.md
            # и отчитается в /agent/notes.
            "notes": self.db.notes_to_send(),
            "defaults": {"profile": self.cfg.download.default_profile},
        })

    async def handle_notes(self, request: web.Request) -> web.Response:
        """ПК сохранил правки заметок: {saved: [{video_id, updated_at}]}."""
        if denied := await self._guard(request):
            return denied
        payload = await request.json()
        saved = [
            (str(s.get("video_id") or ""), float(s["updated_at"]))
            for s in payload.get("saved") or []
            if isinstance(s, dict) and isinstance(s.get("updated_at"), (int, float))
        ]
        self.db.mark_notes_sent(saved)
        return web.json_response({"ok": True})

    async def handle_result(self, request: web.Request) -> web.Response:
        if denied := await self._guard(request):
            return denied

        payload = await request.json()
        task_id = int(payload.get("task_id", 0))
        ok = bool(payload.get("ok"))
        self.db.mark(task_id, "done" if ok else "failed", payload.get("error"))

        row = self.db.conn.execute(
            "SELECT video_id FROM queue WHERE id = ?", (task_id,)
        ).fetchone()

        if ok and row and row["video_id"]:
            video_id = row["video_id"]
            # Что скачалось, приложение покажет в «Архиве»: название, размер.
            self.db.upsert_video(
                {"id": video_id, "webpage_url": links.canonical(video_id),
                 "title": payload.get("title"), "channel": payload.get("channel")},
                str(payload.get("folder") or ""),
                str(payload.get("profile") or ""),
                int(payload.get("size") or 0),
            )
            # Ролик лежит в архиве — копия в папке ленты на ПК больше не нужна.
            self.feed.request_cache_delete(video_id)
        return web.json_response({"ok": True})

    async def handle_status(self, request: web.Request) -> web.Response:
        """Агент рассказывает о себе: сколько занято, подключён ли диск."""
        if denied := await self._guard(request):
            return denied

        payload = await request.json()
        previous = self.db.agent_status()
        self.db.save_agent_status(payload)
        # Адрес ПК в домашней сети — для приложения: дома оно берёт ролики
        # с ПК по Wi-Fi, а не с YouTube.
        lan = payload.get("lan")
        self.db.set_state("agent_lan", json.dumps(lan if isinstance(lan, dict) else {}))

        # Когда архив на ПК перевалил за порог: с этого времени приложение
        # напоминает. Ушёл ниже порога (перенесли на диск) — забываем.
        limit = payload.get("buffer_limit") or 0
        used = payload.get("buffer_used") or 0
        if limit:
            pct = used / limit * 100
            was = (previous["buffer_used"] / previous["buffer_limit"] * 100
                   if previous and previous["buffer_limit"] else 0)
            threshold = self.cfg.storage.warn_at_percent
            if pct >= threshold > was:
                self.db.set_state("buffer_warned_at", str(time.time()))
            elif pct < threshold:
                self.db.set_state("buffer_warned_at", "")
        # Ключ, по которому ПК пускает телефон к роликам по Wi-Fi.
        return web.json_response({"ok": True, "lan_token": self._lan_token()})

    # --- ПК для приложения ------------------------------------------------

    def _lan_token(self) -> str:
        """Ключ для раздачи по Wi-Fi: свой, не токен приложения — он ходит
        по домашней сети открытым текстом и открывает только ролики на ПК.
        Создаётся один раз и хранится в базе."""
        token = self.db.get_state("pc_lan_token")
        if not token:
            token = secrets.token_urlsafe(24)
            self.db.set_state("pc_lan_token", token)
        return token

    def pc_status(self) -> dict:
        """ПК для приложения: на связи ли и по каким адресам он дома."""
        row = self.db.agent_status()
        seen = max(self._agent_contact, (row["seen_at"] or 0) if row else 0)
        online = self._agent_waiting > 0 or time.time() - seen < AGENT_ONLINE_SECONDS
        try:
            lan = json.loads(self.db.get_state("agent_lan") or "{}")
        except ValueError:
            lan = {}
        port = lan.get("port")
        hosts = [h for h in lan.get("hosts") or [] if isinstance(h, str)]
        return {
            "online": online,
            "seen_at": seen or None,
            "lan": [f"http://{h}:{port}" for h in hosts] if port else [],
            "lan_token": self._lan_token() if port else None,
        }

    # --- лента на ПК ---------------------------------------------------

    async def handle_cache(self, request: web.Request) -> web.Response:
        """Агент спрашивает, что из ленты скачать и что стереть."""
        if denied := await self._guard(request):
            return denied
        limit = max(1, min(int(request.query.get("limit", 1)), 20))
        return web.json_response({
            "download": self.feed.cache_candidates(limit),
            "delete": self.feed.cache_deletions(),
        })

    async def handle_cache_deletions(self, request: web.Request) -> web.Response:
        """Длинный опрос агента: ответ приходит, как только в приложении
        нажали «Удалить с ПК», — или пустой через wait секунд."""
        if denied := await self._guard(request):
            return denied
        try:
            wait = float(request.query.get("wait", 0))
        except ValueError:
            wait = 0
        wait = max(0.0, min(wait, DELETIONS_WAIT_SECONDS))
        self._agent_waiting += 1
        try:
            items = await self.feed.wait_cache_deletions(wait)
        finally:
            self._agent_waiting -= 1
            self._agent_contact = time.time()
        return web.json_response({"delete": items})

    async def handle_cache_report(self, request: web.Request) -> web.Response:
        """Агент отчитывается о ролике ленты или о том, что место кончилось."""
        if denied := await self._guard(request):
            return denied
        payload = await request.json()
        if payload.get("full"):
            await self._warn_cache_full(payload)
            return web.json_response({"ok": True})
        try:
            self.feed.record_cache(
                str(payload.get("video_id") or ""),
                str(payload.get("status") or ""),
                size=int(payload.get("bytes") or 0),
                path=payload.get("path"),
                error=payload.get("error"),
            )
        except ValueError as exc:
            return web.json_response({"error": str(exc)}, status=400)
        return web.json_response({"ok": True})

    async def _warn_cache_full(self, payload: dict) -> None:
        """Лента на ПК упёрлась в потолок — приложение покажет это сутки."""
        self.db.set_state("cache_full_warned_at", str(time.time()))
        self.db.set_state("cache_full_text", (
            f"Лента на ПК заняла {storage.human_bytes(payload.get('used', 0))} "
            f"из {storage.human_bytes(payload.get('limit', 0))} — новые ролики "
            f"больше не качаются. Реши на экране «На ПК», что удалить, а что в архив."
        ))

    # --- архив из приложения -------------------------------------------

    def save_comment(self, video_id: str, comment: str) -> dict | None:
        """Комментарий с #тегами — в заметку: теги нормализуются, старые имена
        слитых тегов ведут в новые. Пустой комментарий заводит заметку, только
        если она уже была: стёр всё — значит, заметка теперь пустая."""
        comment = comment.strip()
        text = tagmod.strip_tags(comment, keep_lines=True)
        tag_list = list(dict.fromkeys(
            self.db.resolve_alias(t)
            for t in tagmod.extract(comment, do_normalize=self.cfg.tags.normalize)
        ))
        if text or tag_list or self.db.get_note(video_id) is not None:
            self.db.save_note(video_id, text=text, raw=comment, tag_list=tag_list)
        return self.db.note(video_id)

    async def archive_from_app(self, video_id: str, comment: str,
                               profile: str | None) -> dict:
        """«В архив» из приложения: заметка с тегами и задание в очередь ПК.

        Ролик остаётся, где был: в ленте его досматривают, и уходит он оттуда
        как обычно. Повторное «В архив» задание не задваивает: ждущему ПК
        меняет качество, не скачавшееся ставит заново, а скачанному или
        качающемуся достаётся только правка заметки."""
        profile = profile or self.cfg.download.default_profile
        if profile not in self.cfg.download.profiles:
            raise ValueError(f"нет профиля {profile!r}")
        self.save_comment(video_id, comment)
        task = self.db.archive_task(video_id)
        if task is None or task["status"] in ("failed", "skipped"):
            self.db.enqueue(links.canonical(video_id), profile=profile, video_id=video_id)
        elif task["status"] == "pending":
            self.db.set_task_profile(task["id"], profile)
        return self.feed.get(video_id)

    async def edit_note(self, video_id: str, comment: str) -> dict | None:
        """Правка заметки: сколько угодно раз, и когда ролик уже скачан и
        даже уехал на внешний диск, — ПК перепишет notes.md."""
        return self.save_comment(video_id, comment)

    def _notices(self) -> list[dict]:
        """То, о чём раньше писал Telegram-бот: не скачалось, архив на ПК
        переполняется. Приложение показывает новое, его время — at."""
        now = time.time()
        notices = []
        seen: set[str] = set()
        for row in self.db.recent_tasks(50):
            # Ролик отправили в архив заново — важно только последнее задание.
            if row["video_id"] in seen:
                continue
            seen.add(row["video_id"])
            finished = row["finished_at"] or 0
            if row["status"] != "failed" or finished < now - FAILED_NOTICE_DAYS * 86400:
                continue
            item = self.feed.get(row["video_id"]) if row["video_id"] else None
            title = (item or {}).get("title") or row["title"] or row["url"]
            notices.append({
                "id": f"failed-{row['id']}", "at": finished, "kind": "failed",
                "video_id": row["video_id"],
                "text": f"Не скачалось «{title}»"
                        + (f": {row['error']}" if row["error"] else ""),
            })
        status = self.db.agent_status()
        if status and status["buffer_limit"]:
            pct = status["buffer_used"] / status["buffer_limit"] * 100
            if pct >= self.cfg.storage.warn_at_percent:
                at = self.db.get_state("buffer_warned_at")
                if not at:
                    at = str(now)
                    self.db.set_state("buffer_warned_at", at)
                hint = ("диск подключён — нажми «Перенести на диск»"
                        if status["archive_connected"]
                        else "подключи внешний диск и нажми «Перенести на диск»")
                notices.append({
                    "id": "buffer", "at": float(at), "kind": "buffer",
                    "text": f"Архив на ПК занят на {pct:.0f}% "
                            f"({storage.human_bytes(status['buffer_used'])} из "
                            f"{storage.human_bytes(status['buffer_limit'])}): {hint}",
                })
        full_at = float(self.db.get_state("cache_full_warned_at", "0") or 0)
        if full_at > now - 86400:
            notices.append({"id": "cache-full", "at": full_at, "kind": "cache",
                            "text": self.db.get_state("cache_full_text", "") or ""})
        notices.sort(key=lambda n: n["at"], reverse=True)
        return notices

    def _task(self, row) -> dict:
        video_id = row["video_id"]
        item = self.feed.get(video_id) if video_id else None
        return {
            "id": row["id"],
            "video_id": video_id,
            "url": row["url"],
            "title": (item or {}).get("title") or row["title"] or "",
            "channel_title": (item or {}).get("channel_title") or row["channel"] or "",
            "duration": (item or {}).get("duration"),
            "profile": row["profile"],
            "status": row["status"],
            "error": row["error"],
            "created_at": row["created_at"],
            "finished_at": row["finished_at"],
            "bytes": row["bytes"],
            "comment": row["comment"] or "",
            "tags": self.db.video_tags(video_id) if video_id else [],
        }

    @staticmethod
    def _search(tasks: list[dict], query: str) -> list[dict]:
        """Ссылка — есть ли этот ролик в архиве. Иначе слова: все должны
        найтись в названии, канале, заметке или тегах («#ложь» — тоже); а
        похожее на id ролика ищется ещё и как id — «electronics» тоже 11
        букв, как id."""
        video_id = links.find_video_id(query)
        by_id = [t for t in tasks if video_id and t["video_id"] == video_id]
        if "://" in query or "youtu" in query.casefold():
            return by_id
        words = query.casefold().split()

        def text(t: dict) -> str:
            tags = " ".join(f"#{tag}" for tag in t["tags"])
            return f"{t['title']} {t['channel_title']} {t['comment']} {tags}".casefold()

        by_text = [t for t in tasks if all(w in text(t) for w in words)]
        return by_id + [t for t in by_text if t not in by_id]

    def archive_overview(self, limit: int = 100, query: str | None = None) -> dict:
        """Для экрана «Архив» в приложении: задания, ПК и его диск, и что
        стоит знать (бывшие сообщения бота). query — поиск по всему архиву,
        а не только по последним limit заданиям."""
        query = (query or "").strip()
        rows = self.db.recent_tasks(1_000_000 if query else limit)
        tasks = [self._task(row) for row in rows]
        if query:
            tasks = self._search(tasks, query)[:limit]
        pc = self.pc_status()
        status = self.db.agent_status()
        if status:
            pc.update(
                buffer_used=status["buffer_used"] or 0,
                buffer_limit=status["buffer_limit"] or 0,
                archive_connected=bool(status["archive_connected"]),
                waiting=status["waiting"] or 0,
                videos=status["videos"] or 0,
                total_bytes=status["total_bytes"] or 0,
            )
        pc["backup_pending"] = self.db.command_pending("backup")
        return {
            "query": query or None,
            "tasks": tasks,
            "pending": self.db.pending_count(),
            "pc": pc,
            "notices": self._notices(),
            "warn_at_percent": self.cfg.storage.warn_at_percent,
        }

    def request_backup(self) -> dict:
        """«Перенести на диск»: поручение ПК, выполнит при ближайшей связи."""
        if not self.db.command_pending("backup"):
            self.db.push_command("backup")
        status = self.db.agent_status()
        return {
            "queued": True,
            "online": self.pc_status()["online"],
            "archive_connected": bool(status and status["archive_connected"]),
        }

    async def backfill_titles(self) -> None:
        """Названия старых роликов архива (из Telegram): ПК о них сервер не
        спрашивал, в ленте их нет. oEmbed отвечает и серверу в дата-центре."""
        for video_id in self.db.untitled_tasks():
            item = self.feed.get(video_id)
            if item and item.get("title"):
                continue
            found = await rss.lookup_video(video_id)
            if found and found[0]:
                self.db.remember_title(video_id, links.canonical(video_id), found[0], found[1])
            await asyncio.sleep(1)

    async def handle_health(self, _request: web.Request) -> web.Response:
        return web.json_response({
            "ok": True,
            "queue": self.db.pending_count(),
        })

    def build_app(self) -> web.Application:
        app = web.Application()
        app.add_routes([
            web.get("/health", self.handle_health),
            web.get("/tasks", self.handle_tasks),
            web.post("/tasks/result", self.handle_result),
            web.post("/agent/status", self.handle_status),
            web.post("/agent/notes", self.handle_notes),
            web.get("/agent/cache", self.handle_cache),
            web.post("/agent/cache", self.handle_cache_report),
            web.get("/agent/cache/deletions", self.handle_cache_deletions),
        ])
        app.add_routes(apimod.AppApi(
            self.feed, [self.cfg.hub.token, self.cfg.hub.app_token],
            self.refresher,
            lookup=rss.lookup_video,
            archive=self.archive_from_app,
            meta={
                "profiles": list(self.cfg.download.profiles),
                "default_profile": self.cfg.download.default_profile,
            },
            pc_status=self.pc_status,
            db=self.db,
            edit_note=self.edit_note,
            overview=self.archive_overview,
            backup=self.request_backup,
        ).routes())
        return app

    # --- запуск --------------------------------------------------------

    async def run(self) -> None:
        runner = web.AppRunner(self.build_app())
        await runner.setup()
        site = web.TCPSite(
            runner, self.cfg.hub.listen_host, self.cfg.hub.listen_port
        )
        await site.start()
        log.info(
            "hub слушает http://%s:%s",
            self.cfg.hub.listen_host,
            self.cfg.hub.listen_port,
        )

        background = [
            asyncio.create_task(self.refresher.loop()),
            asyncio.create_task(self.durations.loop()),
        ]
        titles = asyncio.create_task(self.backfill_titles())
        try:
            await asyncio.gather(*background)
        finally:
            for task in (*background, titles):
                task.cancel()
            await runner.cleanup()

    async def shutdown(self) -> None:
        self.db.close()
