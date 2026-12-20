import tempfile
from pathlib import Path

from aiohttp.test_utils import AioHTTPTestCase

from ytarchive import lan

VIDEO = "abcDEF12345"


class LanServerTest(AioHTTPTestCase):
    """Раздача ленты по Wi-Fi: только по ключу, файл ролика с перемоткой."""

    async def get_application(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.root = Path(self.tmp.name)
        self.token: str | None = "lan-key"
        return lan.LanServer(self.root, lambda: self.token).build_app()

    async def asyncTearDown(self):
        await super().asyncTearDown()
        self.tmp.cleanup()

    def put(self, relative: str, data: bytes) -> Path:
        path = self.root / relative
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(data)
        return path

    async def test_key_required(self):
        for headers in ({}, {"Authorization": "Bearer чужой"}, {"Authorization": "lan-key"}):
            resp = await self.client.get("/ping", headers=headers)
            self.assertEqual(resp.status, 401, headers)
        resp = await self.client.get("/ping", headers={"Authorization": "Bearer lan-key"})
        self.assertEqual(resp.status, 200)

    async def test_no_key_yet_lets_nobody_in(self):
        self.token = None
        resp = await self.client.get("/ping", headers={"Authorization": "Bearer "})
        self.assertEqual(resp.status, 503)

    async def test_serves_video_with_ranges(self):
        self.put(f"Канал [x]/2026-12-19 — Ролик [{VIDEO}].mp4", b"0123456789" * 100)
        self.put(f"Канал [x]/2026-12-19 — Ролик [{VIDEO}].mp4.part", b"z" * 5000)
        self.put(f"Канал [x]/2026-12-19 — Ролик [{VIDEO}].jpg", b"j" * 9000)
        auth = {"Authorization": "Bearer lan-key"}

        resp = await self.client.get(f"/feed/{VIDEO}", headers=auth)
        self.assertEqual(resp.status, 200)
        self.assertEqual(resp.headers["Content-Type"], "video/mp4")
        self.assertEqual(len(await resp.read()), 1000)

        resp = await self.client.get(f"/feed/{VIDEO}", headers={**auth, "Range": "bytes=10-19"})
        self.assertEqual(resp.status, 206)
        self.assertEqual(await resp.read(), b"0123456789")

        resp = await self.client.get("/feed/zzzzzzzzzzz", headers=auth)
        self.assertEqual(resp.status, 404)
        resp = await self.client.get("/feed/..%2F..%2Fetc", headers=auth)
        self.assertEqual(resp.status, 400)
        resp = await self.client.get(f"/feed/{VIDEO}")
        self.assertEqual(resp.status, 401)


class AddressTest(AioHTTPTestCase):
    async def get_application(self):
        return lan.LanServer(Path("."), lambda: None).build_app()

    async def test_addresses_are_not_loopback(self):
        for address in lan.lan_addresses():
            self.assertFalse(address.startswith("127."))
