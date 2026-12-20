"""Лента на ПК — телефону по домашней сети.

Дома телефон берёт ролик не у YouTube, а с ПК, где он уже лежит: не нужна
проверка «вы не робот», не тратятся запросы к YouTube с домашнего IP,
перемотка мгновенная. Не дома или ПК выключен — приложение играет с YouTube.

Свой адрес в домашней сети агент сообщает серверу, сервер — приложению.
Пускает по ключу, который выдаёт сервер (у телефона тот же): токены сервера
и приложения сюда не годятся, по домашней сети запросы идут открытым текстом.
"""

from __future__ import annotations

import hmac
import logging
import socket
from collections.abc import Callable
from pathlib import Path

from aiohttp import web

from . import links, pccache

log = logging.getLogger(__name__)

# Что из файлов ролика можно отдавать плееру; .part — недокачанное.
MEDIA_SUFFIXES = frozenset({".mp4", ".m4a", ".webm", ".mkv", ".mp3", ".opus"})


def lan_addresses() -> list[str]:
    """Адрес ПК в домашней сети — тот, через который он ходит наружу.
    UDP-«соединение» ничего не отправляет, только выбирает маршрут."""
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        sock.connect(("192.0.2.1", 9))  # TEST-NET: до него пакеты не доходят
        address = sock.getsockname()[0]
    except OSError:
        return []
    finally:
        sock.close()
    return [] if address.startswith("127.") or address == "0.0.0.0" else [address]


def media_file(root: Path, video_id: str) -> Path | None:
    """Сам ролик в папке ленты: самый большой из подходящих файлов."""
    found = [p for p in pccache.files_of(root, video_id)
             if p.suffix.lower() in MEDIA_SUFFIXES]
    return max(found, key=lambda p: p.stat().st_size, default=None)


class LanServer:
    """HTTP для телефона: GET /ping и GET /feed/{id} — файл ролика, с
    поддержкой Range, чтобы плеер мог перематывать."""

    def __init__(self, root: Path, token: Callable[[], str | None]):
        """root — папка ленты на ПК; token() — ключ от сервера, None — ещё
        не получен (тогда ПК никого не пускает)."""
        self.root = root
        self._token = token
        self._runner: web.AppRunner | None = None

    def _check(self, request: web.Request) -> None:
        token = self._token()
        if not token:
            raise web.HTTPServiceUnavailable(text="ПК ещё не получил ключ от сервера")
        header = request.headers.get("Authorization", "")
        given = header.removeprefix("Bearer ").encode(errors="surrogateescape")
        # compare_digest — чтобы ключ нельзя было подобрать по времени ответа.
        if not header.startswith("Bearer ") or not hmac.compare_digest(given, token.encode()):
            raise web.HTTPUnauthorized(text="unauthorized")

    async def ping(self, request: web.Request) -> web.Response:
        self._check(request)
        return web.json_response({"ok": True})

    async def feed_file(self, request: web.Request) -> web.StreamResponse:
        self._check(request)
        video_id = request.match_info["video_id"]
        if not links.is_video_id(video_id):
            raise web.HTTPBadRequest(text="не похоже на id ролика")
        path = media_file(self.root, video_id)
        if path is None:
            raise web.HTTPNotFound(text="на ПК этого ролика нет")
        return web.FileResponse(path)

    def build_app(self) -> web.Application:
        app = web.Application()
        app.add_routes([
            web.get("/ping", self.ping),
            web.get("/feed/{video_id}", self.feed_file),
        ])
        return app

    async def start(self, host: str, port: int) -> bool:
        """False — порт занят или недоступен: агент работает и без раздачи."""
        # Без журнала доступа: плеер шлёт запрос на каждый кусок ролика.
        runner = web.AppRunner(self.build_app(), access_log=None)
        await runner.setup()
        try:
            await web.TCPSite(runner, host, port).start()
        except OSError as exc:
            log.warning("раздача по Wi-Fi не запустилась на %s:%s: %s", host, port, exc)
            await runner.cleanup()
            return False
        self._runner = runner
        log.info("раздача ленты по Wi-Fi: порт %s, адрес дома %s",
                 port, ", ".join(lan_addresses()) or "не определился")
        return True

    async def stop(self) -> None:
        if self._runner is not None:
            await self._runner.cleanup()
            self._runner = None
