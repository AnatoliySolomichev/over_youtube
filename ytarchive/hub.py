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
import logging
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
            "SELECT message_id FROM queue WHERE id = ?", (task_id,)
        ).fetchone()
        reply_to = row["message_id"] if row else None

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
        return web.json_response({"ok": True})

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
        ])
        app.add_routes(apimod.AppApi(
            self.feed, [self.cfg.hub.token, self.cfg.hub.app_token],
            self.refresher, lookup=rss.lookup_video,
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
