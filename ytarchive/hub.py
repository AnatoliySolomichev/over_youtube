"""Сервер: всегда живой пульт.

Живёт на арендованном сервере и ничего не качает. Его дело — принять
ссылку в момент, когда ты её отправил, сразу показать кнопки выбора
качества, запомнить комментарий с тегами (включая все последующие правки)
и держать очередь, пока домашний ПК не включится.

Домашний ПК приходит сам по HTTP и спрашивает: «что качать?». Наружу
сервер ничего не инициирует, поэтому дома не нужно открывать порты —
достаточно исходящего соединения или SSH-туннеля.
"""

from __future__ import annotations

import asyncio
import json
import logging
import secrets
import time

from aiohttp import web

from . import api as apimod
from . import bot as botmod
from . import links, rss, storage, tags as tagmod, ytdlp
from .config import Config
from .db import Database
from .feed import Feed, Refresher

log = logging.getLogger(__name__)

# Через сколько считать взятое агентом задание брошенным и вернуть в очередь.
STALE_TASK_SECONDS = 6 * 3600

# Сколько агент ждёт ответа на длинный опрос «что стереть с ПК». Меньше
# минуты, чтобы обрыв SSH-туннеля замечался быстро.
DELETIONS_WAIT_SECONDS = 50

# ПК считается на связи, если обращался к серверу не раньше этого.
AGENT_ONLINE_SECONDS = 90


class Hub:
    def __init__(self, cfg: Config):
        if not cfg.telegram.bot_token:
            raise ValueError("Не заполнен [telegram].bot_token")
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

        from aiogram import Bot
        from aiogram.client.default import DefaultBotProperties

        self.bot = Bot(
            cfg.telegram.bot_token,
            default=DefaultBotProperties(parse_mode=None),
        )
        self.notifier = botmod.Notifier(self.bot, cfg.telegram.channel_id)
        self.dp = botmod.build_dispatcher(cfg, self.db, self.notifier)
        botmod.register_intake(self.dp, cfg, self.db, self.notifier, self._offer)

        # Когда агент последний раз обращался и сколько его длинных опросов
        # сейчас открыто: пока хоть один открыт, ПК точно на связи.
        self._agent_contact = 0.0
        self._agent_waiting = 0

    # --- реакция на новую ссылку --------------------------------------

    async def _offer(self, task_id: int, url: str, reply_to: int | None) -> None:
        """Отвечает кнопками с весом каждого варианта.

        Вес требует запроса к YouTube. Если сервер его сделать не смог —
        обычно из-за проверки «вы не робот» на IP дата-центра — кнопки
        показываются без размеров: выбрать качество это не мешает.
        """
        try:
            info = await asyncio.to_thread(ytdlp.probe, url, self.cfg)
            options = await asyncio.to_thread(ytdlp.available_options, info, self.cfg)
            head = (
                f"{info.get('title', '')}\n"
                f"{info.get('channel', '')} · "
                f"{(info.get('duration') or 0) // 60} мин"
            )
        except Exception as exc:
            log.warning("не удалось опросить %s: %s", url, exc)
            options = [
                ytdlp.FormatOption(name, name, None)
                for name in self.cfg.download.profiles
            ]
            head = f"{url}\n(размеры недоступны: {type(exc).__name__})"

        await self.notifier.send(
            head,
            reply_to=reply_to,
            markup=botmod.quality_keyboard(
                task_id, options, self.cfg.download.default_profile
            ),
        )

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

        # Задания, брошенные выключенным посреди работы ПК, возвращаем в строй.
        self.db.requeue_stale(STALE_TASK_SECONDS)

        limit = int(request.query.get("limit", 5))
        tasks = self.db.claim_tasks(
            limit, choice_window=self.cfg.hub.choice_window_seconds
        )
        return web.json_response({
            "tasks": tasks,
            "commands": self.db.take_commands(),
            "defaults": {"profile": self.cfg.download.default_profile},
        })

    async def handle_result(self, request: web.Request) -> web.Response:
        if denied := await self._guard(request):
            return denied

        payload = await request.json()
        task_id = int(payload.get("task_id", 0))
        ok = bool(payload.get("ok"))
        self.db.mark(task_id, "done" if ok else "failed", payload.get("error"))

        row = self.db.conn.execute(
            "SELECT message_id, video_id FROM queue WHERE id = ?", (task_id,)
        ).fetchone()
        reply_to = row["message_id"] if row else None

        # Ролик, отправленный в архив из ленты, теперь лежит в архиве —
        # копия в папке ленты на ПК больше не нужна.
        if ok and row and row["video_id"]:
            item = self.feed.get(row["video_id"])
            if item and item["state"] == "archived":
                self.feed.request_cache_delete(row["video_id"])

        if ok:
            langs = ", ".join(payload.get("transcripts") or []) or "нет"
            text = (
                f"✅ Скачано на ПК\n\n"
                f"{payload.get('title', '')}\n{payload.get('channel', '')}\n\n"
                f"качество: {payload.get('profile', '')}\n"
                f"размер: {storage.human_bytes(payload.get('size', 0))}\n"
                f"транскрипты: {langs}"
            )
            if payload.get("had_chapters"):
                text += "\nглавы: есть"
            if payload.get("folder"):
                text += f"\n\n📁 {payload['folder']}"
        else:
            text = f"❌ Не скачалось\n\n{payload.get('error', 'неизвестная ошибка')}"

        await self.notifier.send(text, reply_to=reply_to)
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

        # Предупреждаем один раз на пересечении порога, а не каждый раз.
        limit = payload.get("buffer_limit") or 0
        used = payload.get("buffer_used") or 0
        if limit:
            pct = used / limit * 100
            was = (previous["buffer_used"] / previous["buffer_limit"] * 100
                   if previous and previous["buffer_limit"] else 0)
            threshold = self.cfg.storage.warn_at_percent
            if pct >= threshold > was:
                hint = ("Диск подключён — жми /backup."
                        if payload.get("archive_connected")
                        else "Воткни внешний диск и запусти /backup.")
                await self.notifier.send(
                    f"⚠️ Буфер на ПК занят на {pct:.0f}% "
                    f"({storage.human_bytes(used)} из "
                    f"{storage.human_bytes(limit)}).\n{hint}"
                )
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
        """Раз в полдня, не чаще: лента на ПК упёрлась в потолок."""
        last = float(self.db.get_state("cache_full_warned_at", "0") or 0)
        if time.time() - last < 12 * 3600:
            return
        self.db.set_state("cache_full_warned_at", str(time.time()))
        summary = self.feed.cache_summary()
        await self.notifier.send(
            f"⚠️ Лента на ПК заняла {storage.human_bytes(payload.get('used', 0))} "
            f"из {storage.human_bytes(payload.get('limit', 0))} — новые ролики "
            f"больше не качаются.\n"
            f"Ждут решения: {summary['undecided']}. Открой в приложении "
            f"«На ПК» и реши, что удалить, а что в архив."
        )

    async def archive_from_app(self, video_id: str, comment: str,
                               profile: str | None) -> dict:
        """«В архив» из приложения — то же, что ссылка с комментарием в
        Telegram: заметка с тегами и задание в общую очередь."""
        profile = profile or self.cfg.download.default_profile
        if profile not in self.cfg.download.profiles:
            raise ValueError(f"нет профиля {profile!r}")
        item = self.feed.get(video_id)

        text = " ".join(tagmod.strip_tags(comment).split())
        tag_list = [
            self.db.resolve_alias(t)
            for t in tagmod.extract(comment, do_normalize=self.cfg.tags.normalize)
        ]
        if text or tag_list:
            self.db.save_note(video_id, text=text, raw=comment, tag_list=tag_list)
        self.db.enqueue(links.canonical(video_id), profile=profile, video_id=video_id)
        self.feed.set_state(video_id, "archived")

        head = (item or {}).get("title") or video_id
        channel = (item or {}).get("channel_title") or ""
        await self.notifier.send(
            f"📥 В архив из приложения · {profile}\n\n{head}\n{channel}"
            + (f"\n\n{comment.strip()}" if comment.strip() else "")
        )
        return self.feed.get(video_id)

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

        refresher = asyncio.create_task(self.refresher.loop())
        try:
            await self.dp.start_polling(self.bot, handle_signals=False)
        finally:
            refresher.cancel()
            await runner.cleanup()

    async def shutdown(self) -> None:
        await self.bot.session.close()
        self.db.close()
