"""Архив для приложения без сервера: телефон → ПК по домашней сети."""

import asyncio
import tempfile
import time
import unittest
from pathlib import Path
from unittest import mock

from aiohttp.test_utils import AioHTTPTestCase

from ytarchive import config as configmod
from ytarchive.db import Database
from ytarchive.lan import LanServer
from ytarchive.phone import PhoneArchive

KEY = {"Authorization": "Bearer phone-key"}


def vid(n: int) -> str:
    return f"VIDEO{n:06d}"


def agent_config(root: Path):
    (root / "config.toml").write_text(
        'role = "agent"\n'
        '[agent]\ntoken = "x"\nlan_key = "phone-key"\n'
        f'[storage]\nbuffer = "{root / "buffer"}"\narchive = "{root / "disk"}"\n'
        '[download]\ndefault_profile = "360p"\n'
        '[download.profiles]\n"360p" = "b"\naudio = "ba"\n',
        encoding="utf-8")
    return configmod.load(root / "config.toml")


class PhoneArchiveTest(AioHTTPTestCase):
    async def get_application(self):
        self.tmp = tempfile.TemporaryDirectory()
        root = Path(self.tmp.name)
        self.cfg = agent_config(root)
        self.db = Database(root / "archive.db")
        self.woken = 0
        self.phone = PhoneArchive(self.cfg, self.db, self.wake)
        server = LanServer(root / "feed", lambda: None, key="phone-key", archive=self.phone)
        return server.build_app()

    def wake(self):
        self.woken += 1

    async def asyncTearDown(self):
        await super().asyncTearDown()
        self.db.close()
        self.tmp.cleanup()

    async def test_key_required(self):
        resp = await self.client.get("/archive/status")
        self.assertEqual(resp.status, 401)
        resp = await self.client.get("/ping", headers=KEY)
        self.assertEqual(resp.status, 200)

    async def test_tasks_from_phone(self):
        task = {"video_id": vid(1), "profile": "audio", "comment": "Лекция",
                "raw": "Лекция #наука", "tags": ["наука"], "note_updated_at": 100.0}
        resp = await self.client.post("/archive/tasks", headers=KEY, json={"tasks": [task]})
        self.assertEqual(await resp.json(), {"accepted": [vid(1)]})
        self.assertEqual(self.woken, 1)
        self.assertEqual(self.db.note(vid(1))["tags"], ["наука"])
        # Повтор не задваивает, а меняет качество ждущему.
        task["profile"] = "360p"
        await self.client.post("/archive/tasks", headers=KEY, json={"tasks": [task, {"video_id": "плохой"}]})
        rows = self.db.conn.execute("SELECT profile, status FROM queue").fetchall()
        self.assertEqual([tuple(r) for r in rows], [("360p", "pending")])

        resp = await self.client.get("/archive/status", headers=KEY)
        data = await resp.json()
        self.assertEqual([(t["video_id"], t["status"]) for t in data["tasks"]], [(vid(1), "pending")])
        self.assertEqual(data["pc"]["buffer_limit"], self.cfg.storage.buffer_limit_bytes)

        resp = await self.client.post("/archive/tasks", headers=KEY, json={"bad": 1})
        self.assertEqual(resp.status, 400)

    async def test_downloaded_video_gets_only_the_note(self):
        folder = Path(self.tmp.name) / "buffer" / "Канал" / "ролик"
        folder.mkdir(parents=True)
        self.db.upsert_video({"id": vid(2), "webpage_url": "u", "title": "Ролик"},
                             "Канал/ролик", "360p", 10)
        await self.client.post("/archive/tasks", headers=KEY, json={"tasks": [
            {"video_id": vid(2), "comment": "Старое", "raw": "Старое", "tags": [],
             "note_updated_at": 1.0}]})
        self.assertEqual(self.db.conn.execute("SELECT COUNT(*) FROM queue").fetchone()[0], 0)
        resp = await self.client.post("/archive/notes", headers=KEY, json={"notes": [
            {"video_id": vid(2), "text": "Новое", "raw": "Новое #a", "tags": ["a"], "updated_at": 2.0}]})
        self.assertEqual((await resp.json())["saved"], [{"video_id": vid(2), "updated_at": 2.0}])
        self.assertIn("#a", (folder / "notes.md").read_text(encoding="utf-8"))
        resp = await self.client.get("/archive/status", headers=KEY)
        self.assertEqual([v["title"] for v in (await resp.json())["videos"]], ["Ролик"])

    async def test_older_note_does_not_replace_newer(self):
        """Телефон восстановили из старой копии: в ней правка, которую он тогда
        не успел отправить. Здешнюю, более новую, она не затирает."""
        def note(text, tag, at):
            return {"video_id": vid(3), "text": text, "raw": f"{text} #{tag}", "tags": [tag], "updated_at": at}

        await self.client.post("/archive/notes", headers=KEY, json={"notes": [note("Новое", "новый", 20.0)]})
        resp = await self.client.post("/archive/notes", headers=KEY, json={"notes": [note("Старое", "старый", 10.0)]})
        # Телефону — «сохранено», иначе присылал бы её при каждой встрече.
        self.assertEqual((await resp.json())["saved"], [{"video_id": vid(3), "updated_at": 10.0}])
        await self.client.post("/archive/tasks", headers=KEY, json={"tasks": [
            {"video_id": vid(3), "comment": "Старое", "raw": "Старое #старый", "tags": ["старый"],
             "note_updated_at": 10.0}]})
        saved = self.db.note(vid(3))
        self.assertEqual((saved["text"], saved["tags"], saved["updated_at"]), ("Новое", ["новый"], 20.0))
        # Сама правка — новее: проходит, и то же время тоже (повтор безвреден).
        for text in ("Ещё новее", "Ещё новее"):
            await self.client.post("/archive/notes", headers=KEY, json={"notes": [note(text, "новый", 30.0)]})
        self.assertEqual(self.db.note(vid(3))["text"], "Ещё новее")

    async def test_backup_request(self):
        resp = await self.client.post("/archive/backup", headers=KEY)
        self.assertEqual((await resp.json())["queued"], True)
        self.assertTrue(self.phone.backup_requested)


class RetryTest(unittest.TestCase):
    def test_transient_failures_are_retried(self):
        with tempfile.TemporaryDirectory() as tmp:
            db = Database(Path(tmp) / "a.db")
            try:
                old = time.time() - 4 * 3600
                for n, (error, attempts) in enumerate([
                    ("ERROR: unable to download video data: HTTP Error 403: Forbidden", 1),
                    ("Video unavailable. This content is not available on this country domain", 1),
                    ("HTTP Error 429: Too Many Requests", 3),
                ]):
                    db.conn.execute(
                        "INSERT INTO queue(video_id, url, status, error, attempts, finished_at) "
                        "VALUES(?, 'u', 'failed', ?, ?, ?)", (vid(n), error, attempts, old))
                db.conn.commit()
                self.assertEqual(db.retry_failed(), 1)
                rows = db.conn.execute("SELECT video_id, status FROM queue ORDER BY id").fetchall()
                self.assertEqual([r["status"] for r in rows], ["pending", "failed", "failed"])
            finally:
                db.close()


class AgentLocalQueueTest(unittest.TestCase):
    def test_phone_task_is_downloaded(self):
        from ytarchive.agent import Agent

        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            cfg = agent_config(root)
            agent = Agent(cfg)
            try:
                agent.phone.add_tasks([{"video_id": vid(1), "profile": "audio"},
                                       {"video_id": vid(2)}])
                calls = []

                def process(url, profile, cfg_, db):
                    calls.append((url, profile))
                    if len(calls) == 2:
                        raise RuntimeError("HTTP Error 403: Forbidden")

                with mock.patch("ytarchive.worker.process", process):
                    self.assertTrue(asyncio.run(agent._run_local_task()))
                    self.assertTrue(asyncio.run(agent._run_local_task()))
                    self.assertFalse(asyncio.run(agent._run_local_task()))
                self.assertEqual([p for _, p in calls], ["audio", "360p"])
                status = {t["video_id"]: (t["status"], t["error"]) for t in agent.phone.status()["tasks"]}
                self.assertEqual(status[vid(1)], ("done", None))
                self.assertEqual(status[vid(2)][0], "failed")
            finally:
                agent.close()


if __name__ == "__main__":
    unittest.main()
