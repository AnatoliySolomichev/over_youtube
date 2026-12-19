"""Агент: домашний ПК.

Забирает у сервера задания, по которым решение уже принято — качество
выбрано, комментарий написан. Сам ничего не решает и никого не ждёт:
включился, разобрал накопившееся, отчитался.

Наружу открывать ничего не надо: агент всегда сам ходит к серверу.

Когда заданий архива нет, агент качает ленту на ПК ([feed_cache]):
непросмотренное по одному ролику с паузой. Задания архива всегда первыми.
"""

from __future__ import annotations

import asyncio
import logging
import time

import aiohttp

from . import backup as backupmod
from . import pccache, storage, worker
from .config import Config
from .db import Database

log = logging.getLogger(__name__)

RETRY_FIRST_SECONDS = 5.0
CACHE_FAILURES_BEFORE_PAUSE = 3
CACHE_PAUSE_SECONDS = 3600


class Agent:
    def __init__(self, cfg: Config):
        if not cfg.agent.token:
            raise ValueError("Не заполнен [agent].token")
        self.cfg = cfg
        self.db = Database(cfg.db_path)
        self.base = cfg.agent.hub_url
        self._headers = {"Authorization": f"Bearer {cfg.agent.token}"}
        self._cache_full_reported = False
        # Несколько неудач подряд — это обычно общий сбой (YouTube поменял
        # защиту, yt-dlp устарел), а не плохие ролики. Тогда лента на ПК
        # ждёт час, чтобы не истратить попытки всех роликов разом.
        self._cache_failures = 0
        self._cache_paused_until = 0.0

    # --- обмен с сервером ---------------------------------------------

    async def _get_tasks(self, session: aiohttp.ClientSession) -> dict:
        async with session.get(
            f"{self.base}/tasks", params={"limit": 5}, headers=self._headers
        ) as resp:
            resp.raise_for_status()
            return await resp.json()

    async def _report(self, session: aiohttp.ClientSession, payload: dict) -> None:
        try:
            async with session.post(
                f"{self.base}/tasks/result", json=payload, headers=self._headers
            ) as resp:
                resp.raise_for_status()
        except Exception as exc:
            # Отчёт не дошёл — задание отработано, но сервер об этом не знает.
            # Он вернёт его в очередь по таймауту, а дедупликация не даст
            # скачать второй раз.
            log.error("не удалось отчитаться о задании %s: %s",
                      payload.get("task_id"), exc)

    async def _send_status(self, session: aiohttp.ClientSession) -> None:
        used, _free = worker.buffer_usage(self.cfg)
        stats = self.db.stats()
        payload = {
            "buffer_used": used,
            "buffer_limit": self.cfg.storage.buffer_limit_bytes,
            "archive_connected": backupmod.archive_available(self.cfg),
            "waiting": len(self.db.buffer_videos()),
            "videos": stats["videos"],
            "total_bytes": stats["bytes"],
        }
        try:
            async with session.post(
                f"{self.base}/agent/status", json=payload, headers=self._headers
            ) as resp:
                resp.raise_for_status()
        except Exception as exc:
            log.debug("статус не отправлен: %s", exc)

    # --- работа --------------------------------------------------------

    async def _run_task(self, session: aiohttp.ClientSession, task: dict) -> None:
        profile = task.get("profile") or self.cfg.download.default_profile
        url = task["url"]
        log.info("качаю %s (%s)", url, profile)

        # Комментарий и теги пришли вместе с заданием — они уже написаны,
        # пока ты смотрел ролик. Кладём в базу до скачивания, чтобы
        # notes.md появился сразу вместе с папкой.
        if task.get("video_id") and (task.get("comment") or task.get("tags")):
            self.db.save_note(
                task["video_id"],
                text=task.get("comment") or "",
                raw=task.get("comment") or "",
                tag_list=task.get("tags") or [],
                message_id=task.get("message_id"),
            )

        try:
            result = await asyncio.to_thread(
                worker.process, url, profile, self.cfg, self.db
            )
        except worker.BufferFull as exc:
            log.warning("буфер полон: %s", exc)
            await self._report(session, {
                "task_id": task["id"], "ok": False,
                "error": f"{exc}",
            })
            return
        except Exception as exc:
            log.exception("задание %s провалилось", task["id"])
            await self._report(session, {
                "task_id": task["id"], "ok": False, "error": str(exc),
            })
            return

        await self._report(session, {
            "task_id": task["id"],
            "ok": True,
            "title": result.title,
            "channel": result.channel,
            "profile": result.profile,
            "size": result.size,
            "transcripts": result.transcripts,
            "had_chapters": result.had_chapters,
            "folder": str(result.folder.relative_to(self.cfg.storage.buffer)),
        })

    async def _run_command(self, command: str) -> None:
        if command != "backup":
            log.warning("незнакомое поручение: %s", command)
            return
        try:
            report = backupmod.run(self.cfg, self.db)
            log.info(
                "перенесено %d роликов, %s, освобождено %s",
                report.moved,
                storage.human_bytes(report.bytes_moved),
                storage.human_bytes(report.freed),
            )
        except backupmod.ArchiveUnavailable as exc:
            log.warning("%s", exc)

    # --- лента на ПК ---------------------------------------------------

    async def _cache_report(self, session: aiohttp.ClientSession,
                            payload: dict) -> None:
        try:
            async with session.post(
                f"{self.base}/agent/cache", json=payload, headers=self._headers
            ) as resp:
                resp.raise_for_status()
        except Exception as exc:
            # Не дошло — не страшно: сервер предложит ролик снова, а файл уже
            # лежит, и yt-dlp второй раз его не качает.
            log.warning("отчёт о ленте на ПК не дошёл: %s", exc)

    async def _cache_step(self, session: aiohttp.ClientSession) -> bool:
        """Шаг ленты на ПК: стереть то, что решено удалить, и скачать
        следующий ролик. True — ролик скачан, можно сразу за следующим."""
        fc = self.cfg.feed_cache
        try:
            async with session.get(
                f"{self.base}/agent/cache", params={"limit": 1},
                headers=self._headers,
            ) as resp:
                if resp.status == 404:
                    return False  # сервер ещё старый
                resp.raise_for_status()
                data = await resp.json()
        except aiohttp.ClientError as exc:
            log.debug("лента на ПК: сервер не ответил: %s", exc)
            return False

        # Стирать — даже если скачивание выключили: решение уже принято.
        for item in data.get("delete", []):
            freed = await asyncio.to_thread(pccache.remove, item["video_id"], self.cfg)
            log.info("лента на ПК: стёрт %s, освобождено %s",
                     item["video_id"], storage.human_bytes(freed))
            await self._cache_report(
                session, {"video_id": item["video_id"], "status": "deleted"}
            )

        todo = data.get("download") or []
        if not fc.enabled or not todo or time.time() < self._cache_paused_until:
            return False

        ok, used, free = await asyncio.to_thread(pccache.room, self.cfg)
        if not ok:
            if not self._cache_full_reported:
                log.warning("лента на ПК: места нет (занято %s, свободно %s)",
                            storage.human_bytes(used), storage.human_bytes(free))
                await self._cache_report(session, {
                    "full": True, "used": used, "limit": fc.max_bytes, "free": free,
                })
                self._cache_full_reported = True
            return False
        self._cache_full_reported = False

        item = todo[0]
        log.info("лента на ПК: качаю %s — %s", item["video_id"], item.get("title"))
        report = await asyncio.to_thread(pccache.fetch, item, self.cfg)
        log.info("лента на ПК: %s → %s %s", item["video_id"], report["status"],
                 report.get("error") or storage.human_bytes(report.get("bytes", 0)))
        await self._cache_report(session, report)

        self._cache_failures = self._cache_failures + 1 if report["status"] == "failed" else 0
        if self._cache_failures >= CACHE_FAILURES_BEFORE_PAUSE:
            log.warning("лента на ПК: %d неудачи подряд — пауза на час. Последняя: %s",
                        self._cache_failures, report.get("error"))
            self._cache_paused_until = time.time() + CACHE_PAUSE_SECONDS
            self._cache_failures = 0
            return False
        await asyncio.sleep(fc.pause_seconds)
        return True

    async def run(self) -> None:
        timeout = aiohttp.ClientTimeout(total=None, sock_connect=15)
        # Пауза перед повтором растёт от нескольких секунд до poll_seconds.
        # При загрузке агент стартует чуть раньше SSH-туннеля, и с полной
        # минутой ожидания первое задание зря ждало бы её целиком.
        retry = RETRY_FIRST_SECONDS
        async with aiohttp.ClientSession(timeout=timeout) as session:
            log.info("агент запущен, сервер %s", self.base)
            while True:
                try:
                    await self._send_status(session)
                    data = await self._get_tasks(session)
                except aiohttp.ClientError as exc:
                    log.warning("сервер недоступен (%s), повтор через %.0f с",
                                exc, retry)
                    await asyncio.sleep(retry)
                    retry = min(retry * 2, self.cfg.agent.poll_seconds)
                    continue
                retry = RETRY_FIRST_SECONDS

                for command in data.get("commands", []):
                    await self._run_command(command)

                tasks = data.get("tasks", [])
                if tasks:
                    for task in tasks:
                        await self._run_task(session, task)
                    continue

                # Архиву делать нечего — время ленты на ПК. Скачали ролик —
                # сразу снова спрашиваем: вдруг пришло задание архива.
                if await self._cache_step(session):
                    continue
                await asyncio.sleep(self.cfg.agent.poll_seconds)

    def close(self) -> None:
        self.db.close()
