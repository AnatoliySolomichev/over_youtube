"""Командная строка.

    python -m ytarchive doctor          проверить окружение
    python -m ytarchive channel -w 60   найти id канала (напиши в него что-нибудь)
    python -m ytarchive run             запустить hub (сервер) или agent (ПК)
    python -m ytarchive get <url> [-p]  скачать вручную, без Telegram
    python -m ytarchive status          что в буфере
    python -m ytarchive backup          перенести на внешний диск
    python -m ytarchive find <текст>    поиск по транскриптам
    python -m ytarchive import-takeout <zip>  подписки и история из Takeout
    python -m ytarchive feed            лента подписок с сервера
"""

from __future__ import annotations

import argparse
import asyncio
import json
import logging
import shutil
import sys
import urllib.error
import urllib.request
from datetime import datetime
from pathlib import Path

from . import backup as backupmod
from . import config as configmod
from . import storage, worker
from .db import Database


def _log(verbose: bool) -> None:
    logging.basicConfig(
        level=logging.DEBUG if verbose else logging.INFO,
        format="%(asctime)s %(levelname)-7s %(name)s: %(message)s",
        datefmt="%H:%M:%S",
    )


def cmd_doctor(cfg, _args) -> int:
    """Проверяет всё, без чего система молча ломается.

    Набор проверок зависит от роли: серверу не нужен ffmpeg и внешний диск,
    агенту — токен бота.
    """
    ok = True
    is_hub = cfg.role == "hub"

    def check(name: str, good: bool, hint: str = "") -> None:
        nonlocal ok
        print(f"  {'✓' if good else '✗'} {name}")
        if not good:
            ok = False
            if hint:
                print(f"      {hint}")

    print(f"Роль: {cfg.role} "
          f"({'сервер-пульт' if is_hub else 'домашний ПК, качает'})\n")

    print("Инструменты:")
    if not is_hub:
        check("ffmpeg", shutil.which("ffmpeg") is not None,
              "sudo apt install ffmpeg")
        check("rsync", shutil.which("rsync") is not None,
              "sudo apt install rsync — нужен для переноса на внешний диск")

    deno = cfg.tools.deno
    check(
        f"deno ({deno})", bool(deno and Path(deno).exists()),
        "запусти scripts/setup.sh — без JS-рантайма YouTube отдаёт не все форматы",
    )

    # yt-dlp стареет за месяцы: в декабре 2026 июльская версия получала 403
    # на каждом ролике, и архив ломался молча.
    try:
        import yt_dlp
        from datetime import date

        ver = yt_dlp.version.__version__
        y, m, d = (int(x) for x in ver.split(".")[:3])
        age = (date.today() - date(y, m, d)).days
        check(f"yt-dlp {ver}", age <= 60,
              f"старше {age} дней — YouTube меняет защиту, и старые версии ловят 403. "
              f"Обнови: .venv/bin/pip install -U yt-dlp yt-dlp-ejs")
    except Exception as exc:
        check("yt-dlp", False, f"{exc}")

    try:
        import yt_dlp_ejs  # noqa: F401

        check("yt-dlp-ejs (решатель JS-задач)", True)
    except ImportError:
        check("yt-dlp-ejs (решатель JS-задач)", False,
              "pip install yt-dlp-ejs — одного deno мало, без этого пакета "
              "часть качеств не видна")

    try:
        import curl_cffi  # noqa: F401
        from yt_dlp.networking.impersonate import ImpersonateTarget  # noqa: F401
        import yt_dlp

        ydl = yt_dlp.YoutubeDL({"quiet": True, "no_warnings": True})
        targets = ydl._get_available_impersonate_targets()
        check("curl-cffi (impersonation)", bool(targets),
              "pip install 'curl-cffi>=0.5.10,<0.14' — без него YouTube даёт 429/403")
        ydl.close()
    except Exception as exc:
        check("curl-cffi (impersonation)", False, str(exc))

    print("\nСервисы:")
    url = cfg.tools.pot_provider_url.rstrip("/") + "/ping"
    try:
        with urllib.request.urlopen(url, timeout=5):
            check(f"PO token provider ({cfg.tools.pot_provider_url})", True)
    except (urllib.error.URLError, OSError) as exc:
        check(
            f"PO token provider ({cfg.tools.pot_provider_url})", False,
            f"{exc} — запусти: docker compose up -d\n"
            f"      Без него YouTube не отдаёт субтитры и режет видео 403-й ошибкой.",
        )

    if not is_hub:
        print("\nХранилище:")
        buf = cfg.storage.buffer
        check(f"буфер {buf}", buf.exists() or buf.parent.exists(),
              "путь недоступен — проверь [storage].buffer в config.toml")
        if buf.exists():
            used, free = worker.buffer_usage(cfg)
            pct = used / cfg.storage.buffer_limit_bytes * 100
            print(f"      занято {storage.human_bytes(used)} из "
                  f"{cfg.storage.buffer_limit_gb} ГБ ({pct:.0f}%), "
                  f"свободно на разделе {storage.human_bytes(free)}")
            if free < cfg.storage.min_free_bytes:
                check("свободное место", False,
                      "на разделе меньше min_free_gb — качать некуда")
        connected = backupmod.archive_available(cfg)
        print(f"  {'✓' if connected else '·'} внешний диск {cfg.storage.archive}"
              f" — {'подключён' if connected else 'не подключён (это нормально)'}")
        fc = cfg.feed_cache
        if fc.enabled:
            from . import pccache

            room, used, _free = pccache.room(cfg)
            print(f"  {'✓' if room else '!'} лента на ПК {fc.dir} — занято "
                  f"{storage.human_bytes(used)} из {fc.max_gb:g} ГБ"
                  + ("" if room else " (места нет — скачивание стоит)"))
        else:
            print("  · лента на ПК выключена ([feed_cache].enabled)")

    print("\nСвязь:")
    if is_hub:
        tg = cfg.telegram
        check("bot_token", bool(tg.bot_token), "получи у @BotFather")
        check("channel_id", bool(tg.channel_id),
              "напиши что-нибудь в канал и запусти: "
              "python -m ytarchive channel -w 60")
        check("[hub].token", bool(cfg.hub.token),
              'сгенерируй: python -c "import secrets; '
              'print(secrets.token_urlsafe(32))"')
        print(f"  · слушать будет {cfg.hub.listen_host}:{cfg.hub.listen_port}")
        print("  · API ленты для телефона пускает по "
              + ("[hub].app_token и [hub].token" if cfg.hub.app_token
                 else "[hub].token (свой app_token не задан)"))
    else:
        check("[agent].token", bool(cfg.agent.token),
              "должен совпадать с [hub].token на сервере")
        try:
            with urllib.request.urlopen(
                f"{cfg.agent.hub_url}/health", timeout=5
            ) as resp:
                import json

                data = json.loads(resp.read())
                check(f"сервер {cfg.agent.hub_url}", True)
                print(f"      в очереди на сервере: {data.get('queue', 0)}")
        except (urllib.error.URLError, OSError) as exc:
            check(f"сервер {cfg.agent.hub_url}", False,
                  f"{exc}\n      подними туннель: "
                  f"ssh -N -L {cfg.hub.listen_port}:127.0.0.1:"
                  f"{cfg.hub.listen_port} пользователь@сервер")

    print("\nГотово к работе." if ok else "\nЕсть проблемы — см. выше.")
    return 0 if ok else 1


def cmd_channel(cfg, args) -> int:
    """Находит id канала по свежим сообщениям.

    Из пригласительной ссылки вида t.me/+XXXX id не достаётся никак —
    Bot API их не разбирает. Зато бот-администратор канала получает каждый
    пост, и id виден оттуда. Поэтому: напиши что-нибудь в канал и запусти
    эту команду.
    """
    import json

    token = cfg.telegram.bot_token
    if not token:
        print("Не заполнен [telegram].bot_token", file=sys.stderr)
        return 1

    api = f"https://api.telegram.org/bot{token}"
    wait = int(getattr(args, "wait", 0) or 0)

    try:
        with urllib.request.urlopen(f"{api}/getMe", timeout=15) as resp:
            me = json.loads(resp.read())["result"]
        print(f"Бот: @{me.get('username')} (id={me.get('id')})")
    except Exception as exc:
        print(f"Токен не работает: {exc}", file=sys.stderr)
        return 1

    if wait:
        print(f"Жду сообщение в канале до {wait} с — напиши туда что-нибудь…")

    # long polling: Telegram придержит ответ, пока не появится апдейт
    url = f"{api}/getUpdates?limit=100&timeout={wait}"
    try:
        with urllib.request.urlopen(url, timeout=wait + 20) as resp:
            updates = json.loads(resp.read()).get("result", [])
    except Exception as exc:
        print(f"Не удалось получить апдейты: {exc}", file=sys.stderr)
        return 1

    found: dict[int, tuple[str, str]] = {}
    for upd in updates:
        for key in ("channel_post", "edited_channel_post", "message",
                    "my_chat_member"):
            payload = upd.get(key)
            if not payload:
                continue
            chat = payload["chat"]
            found[chat["id"]] = (
                chat.get("type", "?"),
                chat.get("title") or chat.get("username") or "—",
            )

    if not found:
        print(
            "\nНи одного сообщения не видно. Обычно причина одна из двух:\n"
            "  • бот не администратор канала — проверь в настройках канала\n"
            "  • сообщение написано раньше, чем бота добавили: Telegram\n"
            "    отдаёт боту только то, что появилось после его добавления\n"
            "\nНапиши в канал новое сообщение и повтори команду."
        )
        return 1

    print("\nНайдено:")
    for chat_id, (kind, title) in found.items():
        mark = "  ← это канал" if kind == "channel" else ""
        print(f"  channel_id = {chat_id}   [{kind}] «{title}»{mark}")
    print("\nВпиши нужный id в [telegram].channel_id")
    return 0


def cmd_get(cfg, args) -> int:
    """Скачивает ролик вручную — удобно для проверки без Telegram."""
    db = Database(cfg.db_path)
    profile = args.profile or cfg.download.default_profile

    def progress(d: dict) -> None:
        if d.get("status") == "downloading":
            pct = d.get("_percent_str", "").strip()
            speed = d.get("_speed_str", "").strip()
            print(f"\r  {pct} {speed}   ", end="", flush=True)
        elif d.get("status") == "finished":
            print("\r  скачано, обрабатываю…    ")

    try:
        result = worker.process(args.url, profile, cfg, db, progress=progress)
    except worker.BufferFull as exc:
        print(f"\n{exc}", file=sys.stderr)
        return 1
    finally:
        db.close()

    print(f"\n{result.title}\n{result.channel}")
    print(f"качество:    {result.profile}")
    print(f"размер:      {storage.human_bytes(result.size)}")
    print(f"транскрипты: {', '.join(result.transcripts) or 'нет'}")
    print(f"главы:       {'есть' if result.had_chapters else 'нет'}")
    print(f"папка:       {result.folder}")
    return 0


def cmd_status(cfg, _args) -> int:
    db = Database(cfg.db_path)
    st = backupmod.status(cfg, db)
    stats = db.stats()
    bar = "█" * int(st["percent"] / 10) + "░" * (10 - int(st["percent"] / 10))
    print(f"Буфер   {bar} {st['percent']:.0f}%  "
          f"{storage.human_bytes(st['used'])} из {cfg.storage.buffer_limit_gb} ГБ")
    print(f"Ждут переноса:  {st['waiting']}")
    print(f"В очереди:      {st['queue']}")
    print(f"Внешний диск:   "
          f"{'подключён' if st['archive_connected'] else 'не подключён'}")
    print(f"\nВсего роликов:  {stats['videos']}")
    print(f"Объём архива:   {storage.human_bytes(stats['bytes'])}")
    db.close()
    return 0


def cmd_backup(cfg, _args) -> int:
    db = Database(cfg.db_path)
    try:
        report = backupmod.run(cfg, db)
    except backupmod.ArchiveUnavailable as exc:
        print(exc, file=sys.stderr)
        return 1
    finally:
        db.close()

    print(f"Перенесено роликов:      {report.moved}")
    print(f"Объём:                   {storage.human_bytes(report.bytes_moved)}")
    print(f"Освобождено в буфере:    {storage.human_bytes(report.freed)}")
    if report.notes_synced:
        print(f"Обновлено комментариев:  {report.notes_synced}")
    for failure in report.failed:
        print(f"  ! {failure}")
    return 0


def cmd_find(cfg, args) -> int:
    db = Database(cfg.db_path)
    rows = db.search(" ".join(args.query))
    if not rows:
        print("Ничего не нашлось.")
    for row in rows:
        print(f"\n{row['title']}\n  {row['channel']}")
        print(f"  {row['excerpt']}")
        print(f"  https://youtu.be/{row['video_id']}")
        print(f"  {row['folder']}")
    db.close()
    return 0


class HubApiError(Exception):
    pass


def _hub_request(cfg, method: str, path: str, payload: dict | None = None) -> dict:
    """Запрос к API ленты на сервере — с домашнего ПК, через тот же
    туннель, по которому ходит агент."""
    request = urllib.request.Request(
        f"{cfg.agent.hub_url}{path}",
        data=None if payload is None else json.dumps(payload).encode(),
        method=method,
        headers={
            "Authorization": f"Bearer {cfg.agent.token}",
            "Content-Type": "application/json",
        },
    )
    try:
        with urllib.request.urlopen(request, timeout=60) as resp:
            return json.loads(resp.read())
    except urllib.error.HTTPError as exc:
        if exc.code == 404 and path.startswith("/api/"):
            raise HubApiError(
                "на сервере старая версия без ленты — обнови hub"
            ) from None
        detail = exc.read().decode(errors="replace")[:300]
        raise HubApiError(f"сервер ответил {exc.code}: {detail}") from None
    except (urllib.error.URLError, OSError) as exc:
        raise HubApiError(
            f"сервер {cfg.agent.hub_url} недоступен: {exc} — туннель поднят?"
        ) from None


def _date(ts: float | None) -> str:
    return datetime.fromtimestamp(ts).strftime("%d.%m.%Y") if ts else "—"


def cmd_import_takeout(cfg, args) -> int:
    """Подписки и история просмотров из Google Takeout — в ленту на сервере.

    Разбирается здесь же, а на сервер уходят только id каналов и роликов:
    сам архив Takeout никуда не отправляется.
    """
    from . import takeout

    paths = [Path(p).expanduser() for p in args.paths]
    missing = [str(p) for p in paths if not p.exists()]
    if missing:
        print(f"Нет такого файла: {', '.join(missing)}", file=sys.stderr)
        return 1

    data = takeout.load(paths)
    for line in data.files:
        print(f"  {line}")
    stamps = [ts for ts in data.watched.values() if ts]
    print(f"\nПодписок: {len(data.subscriptions)}")
    print(f"Роликов в истории просмотров: {len(data.watched)}"
          + (f" (с {_date(min(stamps))} по {_date(max(stamps))})" if stamps else ""))
    if not data.subscriptions and not data.watched:
        print("\nНичего не нашлось. Нужны «подписки» и «история» из раздела "
              "YouTube — см. README, раздел «Лента подписок».", file=sys.stderr)
        return 1

    if args.dry_run:
        for channel_id, title in list(data.subscriptions.items())[:20]:
            print(f"  {title or '(без названия)'}  {channel_id}")
        if len(data.subscriptions) > 20:
            print(f"  … и ещё {len(data.subscriptions) - 20}")
        return 0

    subscriptions = list(data.subscriptions.items())
    watched = list(data.watched.items())

    if cfg.role == "hub":
        from .feed import Feed

        db = Database(cfg.db_path)
        try:
            result = Feed(db.conn).import_data(subscriptions, watched)
        finally:
            db.close()
    else:
        # Историю шлём кусками: за годы набираются десятки тысяч роликов,
        # а сервер не принимает запросы больше мегабайта.
        chunk = 5000
        batches = [watched[i:i + chunk]
                   for i in range(0, len(watched), chunk)] or [[]]
        result: dict = {}
        try:
            for n, batch in enumerate(batches):
                part = _hub_request(cfg, "POST", "/api/import", {
                    "subscriptions": [
                        {"channel_id": c, "title": t} for c, t in subscriptions
                    ] if n == 0 else [],
                    "watched": [
                        {"video_id": v, "watched_at": ts} for v, ts in batch
                    ],
                })
                for key, value in part.items():
                    total = key.endswith("_total")
                    result[key] = value if total else result.get(key, 0) + value
        except HubApiError as exc:
            print(exc, file=sys.stderr)
            return 1

    print(f"\nНовых подписок:            {result['subscriptions_added']}"
          f" (всего {result['subscriptions_total']})")
    print(f"Добавлено в историю:       {result['history_added']}")
    if result.get("feed_marked"):
        print(f"Отмечено в ленте:          {result['feed_marked']}")
    print("\nРолики каналов появятся в ленте при ближайшем обходе RSS — "
          "в течение минуты-двух.")
    return 0


def cmd_feed(cfg, args) -> int:
    """Показывает ленту — проверить, что сервер её собирает."""
    shorts = not args.no_shorts
    channels = None
    try:
        if cfg.role == "hub":
            from .feed import Feed, Refresher

            db = Database(cfg.db_path)
            try:
                feed = Feed(db.conn)
                if args.refresh:
                    stats = asyncio.run(Refresher(
                        feed, interval=cfg.feed.refresh_minutes * 60,
                        pause=cfg.feed.request_pause_seconds,
                    ).run_once(force=True))
                    print(f"Проверено каналов: {stats['checked']}, новых роликов: "
                          f"{stats['new']}, ошибок: {stats['errors']}\n")
                if args.channels:
                    channels = feed.channels()
                items = feed.items(shorts=shorts)
            finally:
                db.close()
        else:
            if args.refresh:
                started = _hub_request(cfg, "POST", "/api/refresh").get("started")
                print("Сервер начал обход каналов — новое появится через "
                      "минуту-другую.\n" if started else "Обход уже идёт.\n")
            if args.channels:
                channels = _hub_request(cfg, "GET", "/api/channels")["channels"]
            items = _hub_request(
                cfg, "GET", f"/api/feed?shorts={int(shorts)}"
            )["items"]
    except HubApiError as exc:
        print(exc, file=sys.stderr)
        return 1

    if channels is not None:
        print(f"Подписок: {len(channels)}")
        for ch in channels:
            status = f"ошибка: {ch['error']}" if ch["error"] else (
                f"проверен {_date(ch['ok_at'])}" if ch["ok_at"] else "ещё не проверялся")
            print(f"  {ch['title'] or ch['channel_id']}: "
                  f"непросмотренных {ch['unwatched']}, {status}")
        print()

    print(f"В ленте непросмотренных: {len(items)}")
    if items:
        print("Следующие по порядку (снизу вверх):")
    # Лента идёт сверху вниз, а смотрится снизу вверх — показываем с конца.
    for n, item in enumerate(reversed(items[-args.limit:] if args.limit else items), 1):
        extra = " · Shorts" if item["is_short"] else ""
        if item["state"] == "started":
            extra += f" · остановился на {int(item['position']) // 60} мин"
        print(f"{n:4}. {_date(item['published_at'])}  "
              f"{item['channel_title']} — {item['title']}{extra}")
        print(f"      https://youtu.be/{item['video_id']}")
    return 0


def cmd_run(cfg, _args) -> int:
    """Запускает ту часть, что указана в role."""
    if cfg.role == "hub":
        from .hub import Hub

        hub = Hub(cfg)
        try:
            asyncio.run(hub.run())
        except KeyboardInterrupt:
            print("\nОстановлено.")
        finally:
            asyncio.run(hub.shutdown())
        return 0

    from .agent import Agent

    agent = Agent(cfg)
    try:
        asyncio.run(agent.run())
    except KeyboardInterrupt:
        print("\nОстановлено.")
    finally:
        agent.close()
    return 0


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        prog="ytarchive", description="Личный архив YouTube"
    )
    parser.add_argument("-c", "--config", help="путь к config.toml")
    parser.add_argument("-v", "--verbose", action="store_true")
    sub = parser.add_subparsers(dest="command", required=True)

    sub.add_parser("doctor", help="проверить окружение")
    sub.add_parser("run", help="запустить hub или agent — по role в конфиге")

    p_ch = sub.add_parser("channel", help="найти id канала по сообщению в нём")
    p_ch.add_argument("-w", "--wait", type=int, default=0,
                      help="ждать нового сообщения столько секунд")
    sub.add_parser("status", help="что в буфере")
    sub.add_parser("backup", help="перенести на внешний диск")

    p_get = sub.add_parser("get", help="скачать ролик вручную")
    p_get.add_argument("url")
    p_get.add_argument("-p", "--profile", help="например 360p, audio, text")

    p_find = sub.add_parser("find", help="поиск по транскриптам")
    p_find.add_argument("query", nargs="+")

    p_imp = sub.add_parser(
        "import-takeout",
        help="подписки и история просмотров из Google Takeout — в ленту",
    )
    p_imp.add_argument("paths", nargs="+",
                       help="zip или tgz от Takeout, папка или отдельные файлы")
    p_imp.add_argument("-n", "--dry-run", action="store_true",
                       help="только показать, что нашлось, ничего не отправлять")

    p_feed = sub.add_parser("feed", help="лента подписок с сервера")
    p_feed.add_argument("-n", "--limit", type=int, default=20,
                        help="сколько роликов показать (0 — все)")
    p_feed.add_argument("--refresh", action="store_true",
                        help="сначала обойти все каналы")
    p_feed.add_argument("--channels", action="store_true",
                        help="показать подписки и ошибки RSS")
    p_feed.add_argument("--no-shorts", action="store_true",
                        help="без Shorts")

    args = parser.parse_args(argv)
    _log(args.verbose)

    try:
        cfg = configmod.load(args.config)
    except (FileNotFoundError, ValueError) as exc:
        print(exc, file=sys.stderr)
        return 1

    handlers = {
        "doctor": cmd_doctor, "run": cmd_run, "channel": cmd_channel,
        "get": cmd_get, "status": cmd_status, "backup": cmd_backup,
        "find": cmd_find, "import-takeout": cmd_import_takeout,
        "feed": cmd_feed,
    }
    return handlers[args.command](cfg, args)


if __name__ == "__main__":
    sys.exit(main())
