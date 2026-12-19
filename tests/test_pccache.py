import tempfile
import unittest
from dataclasses import replace
from pathlib import Path
from types import SimpleNamespace

from ytarchive import pccache
from ytarchive.config import FeedCacheConfig


class FilesTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.root = Path(self.tmp.name) / "лента"
        self.cfg = SimpleNamespace(
            feed_cache=replace(FeedCacheConfig(), dir=self.root, max_gb=1),
            storage=SimpleNamespace(min_free_bytes=0),
        )

    def tearDown(self):
        self.tmp.cleanup()

    def put(self, relative: str, size: int = 10) -> Path:
        path = self.root / relative
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(b"x" * size)
        return path

    def test_files_found_by_id_mark_despite_brackets(self):
        a = self.put("Канал [тест]/2026-12-19 — Ролик [abcDEF12345].mp4")
        self.put("Канал [тест]/2026-12-19 — Другой [zzzzzzzzzzz].mp4")
        self.assertEqual(pccache.files_of(self.root, "abcDEF12345"), [a])
        self.assertEqual(pccache.files_of(self.root / "нет", "abcDEF12345"), [])

    def test_remove_cleans_empty_channel_folder(self):
        self.put("Канал/ролик [abcDEF12345].mp4", 100)
        self.put("Канал/ролик [abcDEF12345].mp4.part", 5)
        self.put("Другой/ролик [zzzzzzzzzzz].mp4", 7)
        self.assertEqual(pccache.remove("abcDEF12345", self.cfg), 105)
        self.assertFalse((self.root / "Канал").exists())
        self.assertTrue((self.root / "Другой").exists())
        self.assertEqual(pccache.remove("abcDEF12345", self.cfg), 0)

    def test_room(self):
        ok, used, _free = pccache.room(self.cfg)
        self.assertEqual((ok, used), (True, 0))
        self.cfg.feed_cache = replace(self.cfg.feed_cache, max_gb=0)
        self.assertFalse(pccache.room(self.cfg)[0])

    def test_errors_that_will_not_heal_are_skipped(self):
        gone = pccache.classify_error("abcDEF12345", "ERROR: Private video. Sign in")
        later = pccache.classify_error(
            "abcDEF12345", "Sign in to confirm you're not a bot")
        self.assertEqual((gone["status"], later["status"]), ("skipped", "failed"))


if __name__ == "__main__":
    unittest.main()
