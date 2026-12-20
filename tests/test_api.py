import sqlite3
import unittest

from aiohttp import web
from aiohttp.test_utils import AioHTTPTestCase

from ytarchive.api import AppApi
from ytarchive.feed import Feed
from ytarchive.rss import Entry

CH = "UC" + "a" * 22
AUTH = {"Authorization": "Bearer phone-token"}


def vid(n: int) -> str:
    return f"VIDEO{n:06d}"


class ApiTest(AioHTTPTestCase):
    async def get_application(self):
        self.conn = sqlite3.connect(":memory:")
        self.feed = Feed(self.conn)
        self.looked_up = []
        app = web.Application()
        self.archived = []
        app.add_routes(AppApi(self.feed, ["pc-token", "phone-token", ""],
                              lookup=self.fake_lookup, archive=self.fake_archive,
                              meta={"profiles": ["360p", "audio"],
                                    "default_profile": "360p"},
                              pc_status=lambda: {"online": True,
                                                 "lan": ["http://192.168.0.5:8098"],
                                                 "lan_token": "lan-key"}).routes())
        return app

    async def fake_archive(self, video_id, comment, profile):
        """Вместо очереди архива hub: запоминаем и уводим из ленты."""
        self.archived.append((video_id, comment, profile))
        return self.feed.set_state(video_id, "archived")

    async def fake_lookup(self, video_id):
        """Вместо oEmbed: известен только ролик 8."""
        self.looked_up.append(video_id)
        return ("Найденное название", "Найденный канал") if video_id == vid(8) else None

    async def asyncTearDown(self):
        await super().asyncTearDown()
        self.conn.close()

    def fill(self, *numbers: int) -> None:
        self.feed.add_entries(
            Entry(vid(n), CH, "Канал", f"Ролик {n}", n * 100.0, False)
            for n in numbers
        )

    async def feed_ids(self) -> list[str]:
        resp = await self.client.get("/api/feed", headers=AUTH)
        self.assertEqual(resp.status, 200)
        return [i["video_id"] for i in (await resp.json())["items"]]

    async def test_token_required(self):
        for headers in ({}, {"Authorization": "Bearer wrong"},
                        {"Authorization": "Bearer "}, {"Authorization": "phone-token"}):
            resp = await self.client.get("/api/feed", headers=headers)
            self.assertEqual(resp.status, 401, headers)
        resp = await self.client.get(
            "/api/feed", headers={"Authorization": "Bearer pc-token"})
        self.assertEqual(resp.status, 200)

    async def test_import_then_feed_flow(self):
        resp = await self.client.post("/api/import", headers=AUTH, json={
            "subscriptions": [{"channel_id": CH, "title": "Канал"}],
            "watched": [{"video_id": vid(2), "watched_at": 1700000000}],
        })
        self.assertEqual(resp.status, 200)
        self.assertEqual((await resp.json())["subscriptions_added"], 1)

        self.fill(1, 2, 3, 4)
        self.assertEqual(await self.feed_ids(), [vid(4), vid(3), vid(1)])

        resp = await self.client.post(f"/api/feed/{vid(1)}/move", headers=AUTH)
        self.assertEqual(resp.status, 200)
        self.assertEqual(await self.feed_ids(), [vid(1), vid(4), vid(3)])

        resp = await self.client.post(f"/api/feed/{vid(3)}/move", headers=AUTH,
                                      json={"up": 1})
        self.assertEqual(await self.feed_ids(), [vid(1), vid(3), vid(4)])

        resp = await self.client.post(f"/api/feed/{vid(4)}/position", headers=AUTH,
                                      json={"position": 61, "duration": 600})
        self.assertEqual((await resp.json())["state"], "started")

        resp = await self.client.post(f"/api/feed/{vid(4)}/state", headers=AUTH,
                                      json={"state": "watched"})
        self.assertEqual((await resp.json())["state"], "watched")
        self.assertEqual(await self.feed_ids(), [vid(1), vid(3)])

        resp = await self.client.post("/api/feed/mark-older", headers=AUTH,
                                      json={"video_id": vid(1)})
        self.assertEqual(await resp.json(), {"marked": 1})
        self.assertEqual(await self.feed_ids(), [vid(1)])

    async def test_add_video_by_url(self):
        resp = await self.client.post("/api/feed", headers=AUTH, json={
            "url": f"https://youtu.be/{vid(7)}?t=30", "title": "Похожее",
        })
        self.assertEqual(resp.status, 200)
        item = await resp.json()
        self.assertEqual((item["video_id"], item["source"]), (vid(7), "manual"))
        self.assertEqual(await self.feed_ids(), [vid(7)])
        self.assertEqual(self.looked_up, [])     # название пришло — не спрашиваем

    async def test_add_video_looks_up_title(self):
        resp = await self.client.post("/api/feed", headers=AUTH,
                                      json={"url": f"https://youtu.be/{vid(8)}?si=x"})
        item = await resp.json()
        self.assertEqual((item["title"], item["channel_title"]),
                         ("Найденное название", "Найденный канал"))
        # Не нашлось — ролик всё равно в ленте, просто без названия.
        resp = await self.client.post("/api/feed", headers=AUTH,
                                      json={"url": f"https://youtu.be/{vid(9)}"})
        self.assertEqual(resp.status, 200)
        self.assertEqual((await resp.json())["title"], "")
        self.assertEqual(self.looked_up, [vid(8), vid(9)])

    async def test_channels(self):
        resp = await self.client.post("/api/channels", headers=AUTH, json={
            "url": f"https://www.youtube.com/channel/{CH}", "title": "Канал",
        })
        self.assertEqual(await resp.json(), {"channel_id": CH, "added": True})
        resp = await self.client.get("/api/channels", headers=AUTH)
        channels = (await resp.json())["channels"]
        self.assertEqual([c["channel_id"] for c in channels], [CH])

        resp = await self.client.delete(f"/api/channels/{CH}", headers=AUTH)
        self.assertEqual(resp.status, 200)
        resp = await self.client.delete(f"/api/channels/{CH}", headers=AUTH)
        self.assertEqual(resp.status, 404)

        resp = await self.client.post("/api/channels", headers=AUTH,
                                      json={"url": "https://www.youtube.com/@someone"})
        self.assertEqual(resp.status, 400)

    async def test_bad_input(self):
        self.feed.subscribe(CH)
        self.fill(1)
        cases = [
            (f"/api/feed/{vid(1)}/state", {"state": "liked"}, 400),
            (f"/api/feed/{vid(9)}/state", {"state": "watched"}, 404),
            (f"/api/feed/{vid(1)}/position", {"position": "abc"}, 400),
            (f"/api/feed/{vid(1)}/position", {"position": float("inf")}, 400),
            (f"/api/feed/{vid(1)}/move", {"above": vid(9)}, 404),
            ("/api/feed", {"url": "https://example.com"}, 400),
        ]
        for path, body, status in cases:
            resp = await self.client.post(path, headers=AUTH, json=body)
            self.assertEqual(resp.status, status, (path, body))
        resp = await self.client.post(f"/api/feed/{vid(1)}/state", headers=AUTH,
                                      data="{broken", )
        self.assertEqual(resp.status, 400)

    async def test_pc_cache_and_archive(self):
        self.feed.subscribe(CH)
        self.fill(1, 2)
        self.feed.record_cache(vid(1), "cached", size=5000, path="Канал/1.mp4")

        resp = await self.client.get("/api/feed", headers=AUTH)
        caches = {i["video_id"]: i["cache"] for i in (await resp.json())["items"]}
        self.assertEqual(caches, {vid(1): "cached", vid(2): None})

        resp = await self.client.post(f"/api/feed/{vid(1)}/state", headers=AUTH,
                                      json={"state": "watched"})
        resp = await self.client.get("/api/cache", headers=AUTH)
        data = await resp.json()
        self.assertEqual((data["count"], data["bytes"], data["undecided"]), (1, 5000, 1))
        self.assertEqual(data["items"][0]["video_id"], vid(1))

        resp = await self.client.post(f"/api/feed/{vid(2)}/cache/delete", headers=AUTH)
        self.assertEqual(resp.status, 404)              # его на ПК нет
        resp = await self.client.post(f"/api/feed/{vid(1)}/cache/delete", headers=AUTH)
        self.assertEqual((await resp.json())["cache"], "delete")

        resp = await self.client.post(f"/api/feed/{vid(2)}/archive", headers=AUTH,
                                      json={"comment": "хорошо #история", "profile": "audio"})
        self.assertEqual((await resp.json())["state"], "archived")
        self.assertEqual(self.archived, [(vid(2), "хорошо #история", "audio")])
        self.assertEqual(await self.feed_ids(), [])
        resp = await self.client.post(f"/api/feed/{vid(9)}/archive", headers=AUTH, json={})
        self.assertEqual(resp.status, 404)

        resp = await self.client.get("/api/meta", headers=AUTH)
        self.assertEqual((await resp.json())["default_profile"], "360p")

    async def test_cache_tells_where_the_pc_is(self):
        resp = await self.client.get("/api/cache", headers=AUTH)
        pc = (await resp.json())["pc"]
        self.assertEqual((pc["online"], pc["lan"], pc["lan_token"]),
                         (True, ["http://192.168.0.5:8098"], "lan-key"))

    async def test_history(self):
        self.feed.subscribe(CH)
        self.fill(1, 2, 3)
        for n in (1, 3):
            await self.client.post(f"/api/feed/{vid(n)}/state", headers=AUTH,
                                   json={"state": "watched"})
        resp = await self.client.get("/api/history", headers=AUTH)
        self.assertEqual(resp.status, 200)
        self.assertEqual({i["video_id"] for i in (await resp.json())["items"]},
                         {vid(1), vid(3)})
        resp = await self.client.get("/api/history?limit=1", headers=AUTH)
        self.assertEqual(len((await resp.json())["items"]), 1)
        resp = await self.client.get("/api/history?limit=много", headers=AUTH)
        self.assertEqual(resp.status, 400)

    async def test_refresh_without_refresher(self):
        resp = await self.client.post("/api/refresh", headers=AUTH)
        self.assertEqual(resp.status, 503)


if __name__ == "__main__":
    unittest.main()
