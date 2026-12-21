"""Hub целиком: приложение, агент и заметки — без Telegram-бота."""

import asyncio
import sqlite3
import tempfile
import time
import unittest
from pathlib import Path
from unittest import mock

from aiohttp.test_utils import AioHTTPTestCase

from ytarchive import config as configmod
from ytarchive import links, tags as tagmod
from ytarchive.api import editable_comment
from ytarchive.db import Database
from ytarchive.durations import Durations
from ytarchive.feed import Feed
from ytarchive.rss import Entry

CH = "UC" + "a" * 22
CH2 = "UC" + "b" * 22
APP = {"Authorization": "Bearer phone-token"}
PC = {"Authorization": "Bearer pc-token"}

CONFIG = """
role = "hub"

[hub]
token = "pc-token"
app_token = "phone-token"

[download]
default_profile = "360p"

[download.profiles]
360p = "bv*[height<=360]+ba/b"
audio = "ba"
"""


def vid(n: int) -> str:
    return f"VIDEO{n:06d}"


class HubTest(AioHTTPTestCase):
    async def get_application(self):
        self.tmp = tempfile.TemporaryDirectory()
        root = Path(self.tmp.name)
        (root / "config.toml").write_text(CONFIG, encoding="utf-8")
        # База hub лежит в data/ рядом с проектом — здесь во временной папке.
        self.patch = mock.patch.object(configmod, "PROJECT_ROOT", root)
        self.patch.start()
        cfg = configmod.load(root / "config.toml")
        from ytarchive.hub import Hub

        self.hub = Hub(cfg)
        self.feed = self.hub.feed
        self.db = self.hub.db
        self.feed.subscribe(CH, "Канал")
        self.feed.add_entries(
            Entry(vid(n), CH, "Канал", f"Ролик {n}", n * 100.0, False) for n in (1, 2, 3)
        )
        return self.hub.build_app()

    async def asyncTearDown(self):
        await super().asyncTearDown()
        self.db.close()
        self.patch.stop()
        self.tmp.cleanup()

    async def feed_ids(self) -> list[str]:
        resp = await self.client.get("/api/feed", headers=APP)
        return [i["video_id"] for i in (await resp.json())["items"]]

    async def claim(self) -> dict:
        resp = await self.client.get("/tasks", headers=PC)
        self.assertEqual(resp.status, 200)
        return await resp.json()

    async def test_archive_keeps_video_in_feed(self):
        resp = await self.client.post(f"/api/feed/{vid(2)}/archive", headers=APP,
                                      json={"comment": "Хорошо #История", "profile": "audio"})
        self.assertEqual(resp.status, 200)
        item = await resp.json()
        self.assertEqual((item["state"], item["archive"], item["archive_profile"]),
                         ("new", "pending", "audio"))
        # Досматривается дальше: из ленты не ушёл, в ленте видно, что в архиве.
        self.assertIn(vid(2), await self.feed_ids())
        resp = await self.client.get("/api/feed", headers=APP)
        marks = {i["video_id"]: i["archive"] for i in (await resp.json())["items"]}
        self.assertEqual(marks, {vid(1): None, vid(2): "pending", vid(3): None})

        # Повторное «В архив» задание не задваивает, а меняет качество.
        await self.client.post(f"/api/feed/{vid(2)}/archive", headers=APP,
                               json={"comment": "Хорошо #История #наука", "profile": "360p"})
        rows = self.db.conn.execute("SELECT profile FROM queue WHERE video_id = ?",
                                    (vid(2),)).fetchall()
        self.assertEqual([r["profile"] for r in rows], ["360p"])
        self.assertEqual(self.db.video_tags(vid(2)), ["история", "наука"])

        # Досмотрел до конца — в истории, с отметкой архива.
        await self.client.post(f"/api/feed/{vid(2)}/state", headers=APP, json={"state": "watched"})
        resp = await self.client.get("/api/history", headers=APP)
        history = (await resp.json())["items"]
        self.assertEqual([(i["video_id"], i["state"], i["archive"]) for i in history],
                         [(vid(2), "watched", "pending")])

    async def test_archive_related_video_goes_to_history_not_feed(self):
        resp = await self.client.post(f"/api/feed/{vid(8)}/archive", headers=APP,
                                      json={"comment": "#наука", "title": "Из похожих",
                                            "channel_title": "Другой", "duration": 600})
        self.assertEqual((await resp.json())["state"], "archived")
        self.assertNotIn(vid(8), await self.feed_ids())
        # Досмотренным или удалённым он не становится — остаётся в архиве.
        resp = await self.client.post(f"/api/feed/{vid(8)}/state", headers=APP,
                                      json={"state": "watched"})
        self.assertEqual((await resp.json())["state"], "archived")

    async def test_note_edit_reaches_the_pc(self):
        await self.client.post(f"/api/feed/{vid(1)}/archive", headers=APP,
                               json={"comment": "первое #a"})
        data = await self.claim()
        [task] = data["tasks"]
        self.assertEqual((task["comment"], task["raw"], task["tags"]), ("первое", "первое #a", ["a"]))
        self.assertEqual(data["notes"], [])          # заметка уехала с заданием

        # Правка после того, как ПК забрал задание.
        resp = await self.client.post(f"/api/feed/{vid(1)}/note", headers=APP,
                                      json={"comment": "Первое и второе\n#a #b"})
        note = await resp.json()
        self.assertEqual((note["comment"], note["tags"]), ("Первое и второе\n#a #b", ["a", "b"]))
        resp = await self.client.get(f"/api/feed/{vid(1)}/note", headers=APP)
        self.assertEqual((await resp.json())["comment"], "Первое и второе\n#a #b")

        data = await self.claim()
        [sent] = data["notes"]
        self.assertEqual((sent["video_id"], sent["text"], sent["tags"]),
                         (vid(1), "Первое и второе", ["a", "b"]))
        # Пока ПК не отчитался — правка приходит снова.
        self.assertEqual(len((await self.claim())["notes"]), 1)
        resp = await self.client.post("/agent/notes", headers=PC, json={
            "saved": [{"video_id": vid(1), "updated_at": sent["updated_at"]}]})
        self.assertEqual(resp.status, 200)
        self.assertEqual((await self.claim())["notes"], [])

        # Отчёт о старой правке не глушит новую.
        await self.client.post(f"/api/feed/{vid(1)}/note", headers=APP, json={"comment": "#c"})
        await self.client.post("/agent/notes", headers=PC, json={
            "saved": [{"video_id": vid(1), "updated_at": sent["updated_at"]}]})
        self.assertEqual([n["tags"] for n in (await self.claim())["notes"]], [["c"]])

    async def test_merge_and_delete_tag_rewrite_notes(self):
        await self.client.post(f"/api/feed/{vid(1)}/archive", headers=APP,
                               json={"comment": "Маск лжёт.\n#антисоветизм #лож #тест_связи"})
        await self.claim()

        resp = await self.client.post("/api/tags/merge", headers=APP,
                                      json={"from": "лож", "into": "ложь"})
        self.assertEqual((await resp.json())["videos"], 1)
        # Удаление прячет тег из подсказок, а ролики, где он стоит, не трогает.
        resp = await self.client.delete("/api/tags/тест_связи", headers=APP)
        self.assertEqual(await resp.json(), {"ok": True, "videos": 1})

        resp = await self.client.get(f"/api/feed/{vid(1)}/note", headers=APP)
        self.assertEqual((await resp.json())["comment"],
                         "Маск лжёт.\n#антисоветизм #ложь #тест_связи")
        resp = await self.client.get("/api/tags", headers=APP)
        self.assertEqual({t["tag"] for t in (await resp.json())["tags"]}, {"антисоветизм", "ложь"})
        # Слияние — правка: notes.md на ПК перепишется; удаление — не правка.
        [sent] = (await self.claim())["notes"]
        self.assertEqual(sent["tags"], ["антисоветизм", "ложь", "тест_связи"])
        # Старое имя набрано по привычке — встаёт новое; спрятанный тег набрали
        # снова — он опять в подсказках.
        await self.client.post(f"/api/feed/{vid(2)}/archive", headers=APP,
                               json={"comment": "#лож #тест_связи"})
        self.assertEqual(self.db.video_tags(vid(2)), ["ложь", "тест_связи"])
        resp = await self.client.get("/api/tags", headers=APP)
        self.assertIn("тест_связи", {t["tag"] for t in (await resp.json())["tags"]})

    async def test_search_archive_by_link_or_words(self):
        await self.client.post(f"/api/feed/{vid(1)}/archive", headers=APP,
                               json={"comment": "Хорошая лекция #История"})
        await self.client.post(f"/api/feed/{vid(3)}/archive", headers=APP, json={})

        async def search(q):
            resp = await self.client.get("/api/archive", headers=APP, params={"q": q})
            return [t["video_id"] for t in (await resp.json())["tasks"]]

        self.assertEqual(await search(f"https://youtu.be/{vid(3)}"), [vid(3)])
        self.assertEqual(await search(f"youtube.com/watch?v={vid(1)}&t=40s"), [vid(1)])
        self.assertEqual(await search(vid(1)), [vid(1)])
        self.assertEqual(await search(f"https://youtu.be/{vid(2)}"), [])   # не в архиве
        self.assertEqual(await search("лекция #история"), [vid(1)])
        self.assertEqual(await search("ролик 3"), [vid(3)])                # по названию

    async def test_archive_screen_and_backup(self):
        await self.client.post(f"/api/feed/{vid(1)}/archive", headers=APP, json={"comment": "#a"})
        await self.client.post(f"/api/feed/{vid(3)}/archive", headers=APP, json={})
        tasks = {t["video_id"]: t["id"] for t in (await self.claim())["tasks"]}
        await self.client.post("/tasks/result", headers=PC, json={
            "task_id": tasks[vid(1)], "ok": True, "title": "Ролик 1 (полное)",
            "channel": "Канал", "profile": "360p", "size": 12345, "folder": "Канал/1"})
        await self.client.post("/tasks/result", headers=PC, json={
            "task_id": tasks[vid(3)], "ok": False, "error": "HTTP 403"})
        await self.client.post("/agent/status", headers=PC, json={
            "buffer_used": 90, "buffer_limit": 100, "archive_connected": False,
            "waiting": 4, "videos": 10, "total_bytes": 1000})

        resp = await self.client.get("/api/archive", headers=APP)
        data = await resp.json()
        by_id = {t["video_id"]: t for t in data["tasks"]}
        self.assertEqual((by_id[vid(1)]["status"], by_id[vid(1)]["bytes"], by_id[vid(1)]["tags"]),
                         ("done", 12345, ["a"]))
        self.assertEqual((by_id[vid(3)]["status"], by_id[vid(3)]["error"]), ("failed", "HTTP 403"))
        self.assertEqual((data["pc"]["buffer_used"], data["pc"]["waiting"]), (90, 4))
        kinds = {n["kind"] for n in data["notices"]}
        self.assertEqual(kinds, {"failed", "buffer"})
        buffer_at = next(n["at"] for n in data["notices"] if n["kind"] == "buffer")
        # Время предупреждения не меняется от опроса к опросу.
        resp = await self.client.get("/api/archive", headers=APP)
        self.assertEqual(buffer_at, next(n["at"] for n in (await resp.json())["notices"]
                                         if n["kind"] == "buffer"))

        # Не скачавшееся «В архив» ставит заново — и напоминание уходит.
        await self.client.post(f"/api/feed/{vid(3)}/archive", headers=APP, json={})
        self.assertEqual(self.db.archive_task(vid(3))["status"], "pending")
        resp = await self.client.get("/api/archive", headers=APP)
        self.assertEqual({n["kind"] for n in (await resp.json())["notices"]}, {"buffer"})

        for _ in range(2):
            resp = await self.client.post("/api/archive/backup", headers=APP)
            self.assertEqual((await resp.json())["archive_connected"], False)
        self.assertEqual((await self.claim())["commands"], ["backup"])   # одно поручение

    async def test_old_tasks_get_titles(self):
        # Задание из Telegram: ролика нет ни в ленте, ни в отчётах ПК.
        self.db.enqueue("https://youtu.be/" + vid(9), video_id=vid(9), profile="audio")

        async def lookup(video_id):
            return ("Старый ролик", "Старый канал") if video_id == vid(9) else None

        with mock.patch("ytarchive.rss.lookup_video", lookup):
            await self.hub.backfill_titles()
        resp = await self.client.get("/api/archive", headers=APP, params={"q": "старый"})
        [task] = (await resp.json())["tasks"]
        self.assertEqual((task["video_id"], task["title"], task["channel_title"]),
                         (vid(9), "Старый ролик", "Старый канал"))

    async def test_app_cannot_use_agent_routes(self):
        resp = await self.client.get("/tasks", headers=APP)
        self.assertEqual(resp.status, 401)
        resp = await self.client.post("/agent/notes", headers=APP, json={"saved": []})
        self.assertEqual(resp.status, 401)


class DurationsTest(unittest.TestCase):
    def setUp(self):
        self.conn = sqlite3.connect(":memory:")
        self.feed = Feed(self.conn)
        for ch in (CH, CH2):
            self.feed.subscribe(ch)
        self.feed.add_entries([
            Entry(vid(1), CH, "А", "1", 100, False),
            Entry(vid(2), CH, "А", "2", 200, False),
            Entry(vid(3), CH2, "Б", "3", 300, False),
            Entry(vid(4), CH2, "Б", "Shorts", 400, True),
        ])
        self.feed.set_position(vid(2), 10, 999)     # от плеера — точнее
        self.calls = []

    def tearDown(self):
        self.conn.close()

    def fetch(self, channel, tab):
        self.calls.append((channel, tab))
        pages = {
            (CH, "videos"): {vid(1): 3725, vid(2): 1, "OTHER000001": 60},
            (CH2, "videos"): {},
            (CH2, "streams"): {vid(3): 7200},
        }
        if (channel, tab) not in pages:
            raise RuntimeError("нет такой вкладки")
        return pages[(channel, tab)]

    def durations(self):
        return {i["video_id"]: i["duration"] for i in self.feed.items()}

    def test_fill_from_channel_pages(self):
        filler = Durations(self.feed, pause=0, fetch=self.fetch)
        self.assertEqual(asyncio.run(filler.fill_once()), 2)
        self.assertEqual(self.durations(),
                         {vid(1): 3725, vid(2): 999, vid(3): 7200, vid(4): None})
        # Shorts не спрашиваем; у канала, где всё нашлось, трансляции не нужны.
        self.assertEqual(self.calls, [(CH, "videos"), (CH2, "videos"), (CH2, "streams")])
        self.calls.clear()
        self.assertEqual(asyncio.run(filler.fill_once()), 0)
        self.assertEqual(self.calls, [])

    def test_missing_video_is_retried_later(self):
        filler = Durations(self.feed, pause=0, fetch=lambda ch, tab: {})
        asyncio.run(filler.fill_once())
        calls = []
        filler.fetch = lambda ch, tab: calls.append(ch) or {}
        asyncio.run(filler.fill_once())
        self.assertEqual(calls, [])                  # не долбим страницу каждую минуту
        filler._misses = {v: (1, time.time() - 7 * 3600) for v in filler._misses}
        asyncio.run(filler.fill_once())
        self.assertEqual(sorted(set(calls)), [CH, CH2])


class NotesTextTest(unittest.TestCase):
    def test_replace_tag(self):
        text = "Маск лжёт.\n#антисоветизм #Лож #сталин, а #ложь не трогаем"
        self.assertEqual(tagmod.replace_tag(text, "лож", "ложь"),
                         "Маск лжёт.\n#антисоветизм #ложь #сталин, а #ложь не трогаем")
        self.assertEqual(tagmod.replace_tag("текст #a #b\n#a", "a", None), "текст #b")
        self.assertEqual(tagmod.replace_tag("C# и #c", "c", None), "C# и")
        self.assertEqual(tagmod.replace_tag("без тегов", "a", None), "без тегов")

    def test_strip_tags_keep_lines(self):
        self.assertEqual(tagmod.strip_tags("Первое  #a\n\n\n\nвторое #b", keep_lines=True),
                         "Первое\n\nвторое")

    def test_editable_comment(self):
        self.assertEqual(links.strip_video_links(
            "https://youtu.be/7jR3QgUGPcQ\nХорошо, см. https://example.com #a"),
            "Хорошо, см. https://example.com #a")
        self.assertEqual(editable_comment({"raw": "", "text": "Проверка связи", "tags": ["x", "y"]}),
                         "Проверка связи\n#x #y")
        self.assertEqual(editable_comment(None), "")


class AgentNoteSyncTest(unittest.TestCase):
    """Агент: правка заметки — сразу в notes.md рядом с роликом."""

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        root = Path(self.tmp.name)
        (root / "config.toml").write_text(
            f'role = "agent"\n[agent]\ntoken = "x"\n'
            f'[storage]\nbuffer = "{root / "buffer"}"\narchive = "{root / "disk"}"\n',
            encoding="utf-8")
        self.cfg = configmod.load(root / "config.toml")
        self.db = Database(root / "archive.db")
        self.root = root

    def tearDown(self):
        self.db.close()
        self.tmp.cleanup()

    def test_rewrites_notes_md_in_buffer(self):
        from ytarchive.backup import sync_note

        folder = self.root / "buffer" / "Канал" / "ролик [VIDEO000001]"
        folder.mkdir(parents=True)
        self.db.upsert_video({"id": vid(1), "webpage_url": "https://youtu.be/x",
                              "title": "Ролик"}, "Канал/ролик [VIDEO000001]", "360p", 1)
        self.db.save_note(vid(1), text="Правка", raw="Правка #a", tag_list=["a"],
                          updated_at=1_700_000_000)
        self.assertTrue(sync_note(self.cfg, self.db, vid(1)))
        text = (folder / "notes.md").read_text(encoding="utf-8")
        self.assertIn("# Ролик", text)
        self.assertIn("#a", text)
        self.assertIn("Правка", text)
        self.assertEqual(self.db.notes_needing_sync(), [])

        # Уже перенесён, а диск не подключён — перепишет следующий перенос.
        self.db.mark_archived(vid(1))
        self.db.save_note(vid(1), text="Ещё", raw="Ещё", tag_list=[])
        self.assertFalse(sync_note(self.cfg, self.db, vid(1)))
        self.assertEqual(len(self.db.notes_needing_sync()), 1)
        # Ролик ещё качается — папки нет, notes.md допишет скачивание.
        self.db.save_note(vid(2), text="Новое", raw="Новое", tag_list=[])
        self.assertFalse(sync_note(self.cfg, self.db, vid(2)))


class MigrationTest(unittest.TestCase):
    def test_old_notes_get_sent_marks(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "hub.db"
            conn = sqlite3.connect(path)
            conn.executescript("""
                CREATE TABLE notes (video_id TEXT PRIMARY KEY, message_id INTEGER,
                    text TEXT, raw TEXT, updated_at REAL, synced_at REAL);
                CREATE TABLE queue (id INTEGER PRIMARY KEY AUTOINCREMENT, video_id TEXT,
                    url TEXT NOT NULL, profile TEXT, status TEXT NOT NULL DEFAULT 'pending',
                    message_id INTEGER, attempts INTEGER DEFAULT 0, error TEXT,
                    created_at REAL, started_at REAL, finished_at REAL);
                -- ПК забрал задание в 200; первую заметку знает, правку в 300 — нет.
                INSERT INTO queue(video_id, url, status, started_at) VALUES
                    ('VIDEO000001', 'u', 'done', 200), ('VIDEO000002', 'u', 'done', 200);
                INSERT INTO notes(video_id, text, raw, updated_at) VALUES
                    ('VIDEO000001', 'старое', '', 100), ('VIDEO000002', 'правка', '', 300);
            """)
            conn.commit()
            conn.close()
            db = Database(path)
            try:
                self.assertEqual([n["video_id"] for n in db.notes_to_send()], ["VIDEO000002"])
            finally:
                db.close()


if __name__ == "__main__":
    unittest.main()
