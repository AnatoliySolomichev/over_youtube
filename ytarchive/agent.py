"""Агент: домашний ПК.

Забирает у сервера задания, по которым решение уже принято — качество
выбрано, комментарий написан. Сам ничего не решает и никого не ждёт:
включился, разобрал накопившееся, отчитался.

Наружу открывать ничего не надо: агент всегда сам ходит к серверу.
"""

from __future__ import annotations

import asyncio
import logging
import time

import aiohttp

from . import backup as backupmod
from . import storage, worker
from .config import Config
from .db import Database

log = logging.getLogger(__name__)

RETRY_FIRST_SECONDS = 5.0


class Agent:
    def __init__(self, cfg: Config):
        if not cfg.agent.token:
            raise ValueError("Не заполнен [agent].token")
        self.cfg = cfg
        self.db = Database(cfg.db_path)
        self.base = cfg.agent.hub_url
        self._headers = {"Authorization": f"Bearer {cfg.agent.token}"}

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
                if not tasks:
                    await asyncio.sleep(self.cfg.agent.poll_seconds)
                    continue

                for task in tasks:
                    await self._run_task(session, task)

    def close(self) -> None:
        self.db.close()
