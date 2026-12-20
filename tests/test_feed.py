import asyncio
import sqlite3
import time
import unittest

from ytarchive.feed import Feed, NotFound, activity_factor
from ytarchive.rss import Entry

CH = "UC" + "a" * 22
CH2 = "UC" + "b" * 22


def vid(n: int) -> str:
    return f"VIDEO{n:06d}"   # 11 символов, как у YouTube


def entry(n: int, published: float, *, short: bool = False, channel: str = CH,
          title: str | None = None) -> Entry:
    return Entry(
        video_id=vid(n), channel_id=channel, channel_title="Канал",
        title=title or f"Ролик {n}", published_at=published, is_short=short,
    )


class FeedTest(unittest.TestCase):
    def setUp(self):
        self.conn = sqlite3.connect(":memory:")
        self.feed = Feed(self.conn)
        self.feed.subscribe(CH, "Канал")

    def tearDown(self):
        self.conn.close()

    def order(self, **kw) -> list[str]:
        return [i["video_id"] for i in self.feed.items(**kw)]

    def add(self, *numbers: int) -> None:
        """Ролики с временем публикации 100, 200, … — n-й старше n+1-го."""
        self.feed.add_entries(entry(n, n * 100) for n in numbers)

    # --- лента --------------------------------------------------------

    def test_newest_on_top(self):
        self.assertEqual(self.feed.add_entries([entry(1, 100), entry(3, 300),
                                                entry(2, 200)]), 3)
        self.assertEqual(self.order(), [vid(3), vid(2), vid(1)])

    def test_watched_before_never_shows_up(self):
        self.feed.import_data(watched=[(vid(2), None)])
        self.assertEqual(self.feed.add_entries([entry(1, 100), entry(2, 200)]), 1)
        self.assertEqual(self.order(), [vid(1)])
        self.assertEqual(self.feed.get(vid(2))["state"], "watched")

    def test_known_video_keeps_state_gets_new_title(self):
        self.add(1)
        self.feed.set_state(vid(1), "watched")
        self.assertEqual(self.feed.add_entries([entry(1, 100, title="Новое")]), 0)
        item = self.feed.get(vid(1))
        self.assertEqual((item["state"], item["title"]), ("watched", "Новое"))

    def test_states(self):
        self.add(1, 2)
        self.feed.set_state(vid(1), "dismissed")
        self.assertEqual(self.order(), [vid(2)])
        self.feed.set_state(vid(1), "new")           # отмена
        self.assertEqual(self.order(), [vid(2), vid(1)])
        with self.assertRaises(ValueError):
            self.feed.set_state(vid(1), "liked")
        self.assertIsNone(self.feed.set_state(vid(9), "watched"))

    def test_position_makes_started(self):
        self.add(1)
        item = self.feed.set_position(vid(1), 125.5, duration=600)
        self.assertEqual((item["state"], item["position"], item["duration"]),
                         ("started", 125.5, 600))
        self.assertEqual(self.order(), [vid(1)])
        self.feed.set_state(vid(1), "watched")
        self.assertEqual(self.feed.set_position(vid(1), 10)["state"], "watched")

    def test_shorts_filter(self):
        self.feed.add_entries([entry(1, 100), entry(2, 200, short=True)])
        self.assertEqual(self.order(), [vid(2), vid(1)])
        self.assertEqual(self.order(shorts=False), [vid(1)])

    def test_unsubscribe_hides_until_resubscribed(self):
        self.add(1)
        self.feed.add_video(vid(9))                  # добавлен вручную
        self.assertTrue(self.feed.unsubscribe(CH))
        self.assertEqual(self.order(), [vid(9)])
        self.assertFalse(self.feed.unsubscribe(CH))
        self.assertTrue(self.feed.subscribe(CH))
        self.assertEqual(self.order(), [vid(9), vid(1)])

    # --- отложить -----------------------------------------------------

    def test_move_to_top_then_newer_goes_above(self):
        self.add(1, 2, 3, 4)
        self.feed.move(vid(1))
        self.assertEqual(self.order(), [vid(1), vid(4), vid(3), vid(2)])
        # Вышедшее после «отложить» встаёт выше отложенного.
        self.feed.add_entries([entry(5, time.time() + 60)])
        self.assertEqual(self.order()[:2], [vid(5), vid(1)])

    def test_move_up_n(self):
        self.add(1, 2, 3, 4, 5)
        self.feed.move(vid(1), up=2)
        self.assertEqual(self.order(), [vid(5), vid(4), vid(1), vid(3), vid(2)])
        self.feed.move(vid(2), up=1)
        self.assertEqual(self.order(), [vid(5), vid(4), vid(1), vid(2), vid(3)])
        self.feed.move(vid(3), up=99)               # дальше верха — наверх
        self.assertEqual(self.order()[0], vid(3))

    def test_move_above(self):
        self.add(1, 2, 3, 4, 5)
        self.feed.move(vid(1), above=vid(3))
        self.assertEqual(self.order(), [vid(5), vid(4), vid(1), vid(3), vid(2)])
        self.feed.move(vid(2), above=vid(5))
        self.assertEqual(self.order()[0], vid(2))

    def test_move_counts_visible_only(self):
        self.feed.add_entries([entry(1, 100), entry(2, 200, short=True),
                               entry(3, 300)])
        self.feed.move(vid(1), up=1, shorts=False)   # Shorts не видно
        self.assertEqual(self.order(shorts=False), [vid(1), vid(3)])

    def test_move_errors(self):
        self.add(1, 2)
        self.feed.set_state(vid(2), "watched")
        with self.assertRaises(NotFound):
            self.feed.move(vid(2))
        with self.assertRaises(NotFound):
            self.feed.move(vid(1), above=vid(2))
        with self.assertRaises(ValueError):
            self.feed.move(vid(1), up=0)

    def test_mark_older(self):
        self.add(1, 2, 3, 4, 5)
        self.assertEqual(self.feed.mark_older(vid(3)), 2)
        self.assertEqual(self.order(), [vid(5), vid(4), vid(3)])
        self.assertEqual(self.feed.mark_older(vid(4), inclusive=True,
                                              state="dismissed"), 2)
        self.assertEqual(self.order(), [vid(5)])
        self.assertEqual(self.feed.get(vid(1))["state"], "watched")
        self.assertEqual(self.feed.get(vid(3))["state"], "dismissed")

    # --- вручную, импорт, обход ---------------------------------------

    def test_add_video_goes_on_top_and_returns_watched(self):
        self.add(1, 2)
        self.feed.add_video(vid(7), title="Похожее", channel_id=CH2)
        self.assertEqual(self.order()[0], vid(7))
        self.feed.set_state(vid(1), "watched")
        self.feed.add_video(vid(1))                  # пересмотреть
        self.assertEqual(self.order()[0], vid(1))
        self.assertEqual(self.feed.get(vid(1))["state"], "new")
        # Повторное добавление дописывает название, если его не было, но не затирает.
        self.feed.add_video(vid(8))
        self.feed.add_video(vid(8), title="Узнали позже", channel_title="Канал")
        self.feed.add_video(vid(8), title="Другое")
        self.assertEqual(self.feed.get(vid(8))["title"], "Узнали позже")
        for bad in ("не id", vid(1) + "\n", "VIDEO00000Ж"):
            with self.assertRaises(ValueError):
                self.feed.add_video(bad)
        with self.assertRaises(ValueError):
            self.feed.subscribe(CH + "\n")

    def test_import(self):
        self.add(1, 2)
        result = self.feed.import_data(
            [(CH, "Канал"), (CH2, "Второй"), ("мусор", "")],
            [(vid(1), 1700000000.0), (vid(5), None), ("мусор", None)],
        )
        self.assertEqual(result, {
            "subscriptions_added": 1, "subscriptions_skipped": 1,
            "subscriptions_total": 2, "history_added": 2, "feed_marked": 1,
        })
        self.assertEqual(self.order(), [vid(2)])
        again = self.feed.import_data([(CH2, "")], [(vid(1), None)])
        self.assertEqual((again["subscriptions_added"], again["history_added"]),
                         (0, 0))

    def test_due_channels_backoff(self):
        self.feed.subscribe(CH2)
        self.assertEqual(set(self.feed.due_channels(300)), {CH, CH2})

        # Оба канала живые: последний ролик вышел только что.
        now = time.time()
        self.feed.add_entries([entry(1, now - 60), entry(2, now - 60, channel=CH2)])
        self.feed.record_check(CH, title="Новое имя")
        self.feed.record_check(CH2, error="HTTP 404")
        now = time.time()
        self.assertEqual(self.feed.due_channels(300, now=now), [])
        # Удачный ждёт интервал, неудачный — вдвое дольше.
        self.assertEqual(self.feed.due_channels(300, now=now + 310), [CH])
        self.assertEqual(set(self.feed.due_channels(300, now=now + 610)),
                         {CH, CH2})
        self.assertEqual(set(self.feed.due_channels(300, force=True, now=now)),
                         {CH, CH2})

        channels = {c["channel_id"]: c for c in self.feed.channels()}
        self.assertEqual(channels[CH]["title"], "Новое имя")
        self.assertEqual((channels[CH2]["error"], channels[CH2]["fail_count"]),
                         ("HTTP 404", 1))

    def test_quiet_channels_checked_less_often(self):
        now = time.time()
        day = 86400
        self.assertEqual(activity_factor(now - 2 * day, now), 1)
        self.assertEqual(activity_factor(now - 20 * day, now), 3)
        self.assertEqual(activity_factor(now - 200 * day, now), 12)
        self.assertEqual(activity_factor(now - 900 * day, now), 36)
        self.assertEqual(activity_factor(None, now), 36)

        # Канал, молчащий полгода, при интервале 5 минут ждёт час.
        self.feed.add_entries([entry(1, now - 200 * day)])
        self.feed.record_check(CH)
        checked = time.time()
        self.assertEqual(self.feed.due_channels(300, now=checked + 1800), [])
        self.assertEqual(self.feed.due_channels(300, now=checked + 3610), [CH])
        # Добавленный вручную ролик не делает канал «живым».
        self.feed.add_video(vid(5), channel_id=CH, published_at=now)
        self.assertEqual(self.feed.due_channels(300, now=checked + 1800), [])


if __name__ == "__main__":
    unittest.main()


class PcCacheTest(unittest.TestCase):
    """Лента на ПК: что качать, повторы, удаление только по решению."""

    def setUp(self):
        self.conn = sqlite3.connect(":memory:")
        self.feed = Feed(self.conn)
        self.feed.subscribe(CH, "Канал")
        self.feed.add_entries([entry(1, 100), entry(2, 200, short=True),
                               entry(3, 300), entry(4, 400)])

    def tearDown(self):
        self.conn.close()

    def ids(self, limit=10, **kw):
        return [c["video_id"] for c in self.feed.cache_candidates(limit, **kw)]

    def test_candidates_in_watching_order_without_shorts(self):
        self.assertEqual(self.ids(), [vid(1), vid(3), vid(4)])
        self.feed.set_state(vid(1), "watched")
        self.assertEqual(self.ids(limit=1), [vid(3)])
        self.assertEqual(self.feed.cache_candidates(1)[0]["url"],
                         "https://www.youtube.com/watch?v=" + vid(3))

    def test_retry_rules(self):
        now = time.time()
        self.feed.record_cache(vid(1), "cached", size=1000, path="Канал/a.mp4")
        self.feed.record_cache(vid(3), "failed", error="403")
        self.feed.record_cache(vid(4), "later", error="is_upcoming")
        self.assertEqual(self.ids(now=now), [])
        # Через час — снова, но не больше трёх неудач.
        self.assertEqual(self.ids(now=now + 3700), [vid(3), vid(4)])
        self.feed.record_cache(vid(3), "failed")
        self.feed.record_cache(vid(3), "failed")
        self.assertEqual(self.ids(now=now + 3700), [vid(4)])
        self.feed.record_cache(vid(4), "skipped", error="длиннее 4 ч")
        self.assertEqual(self.ids(now=now + 99999), [])
        with self.assertRaises(ValueError):
            self.feed.record_cache(vid(1), "лежит")

    def test_delete_only_on_request(self):
        self.feed.record_cache(vid(1), "cached", size=1000, path="Канал/a.mp4")
        self.assertEqual(self.feed.get(vid(1))["cache"], "cached")
        # Просмотр сам ничего не удаляет.
        self.feed.set_state(vid(1), "watched")
        self.assertEqual(self.feed.cache_deletions(), [])
        self.assertIsNone(self.feed.request_cache_delete(vid(3)))   # не на ПК
        self.assertEqual(self.feed.request_cache_delete(vid(1))["cache"], "delete")
        self.assertEqual(self.feed.cache_deletions(),
                         [{"video_id": vid(1), "path": "Канал/a.mp4"}])
        self.feed.record_cache(vid(1), "deleted")
        self.assertEqual(self.feed.cache_deletions(), [])
        self.assertEqual(self.feed.cached_items(), [])

    def test_delete_mark_drops_pc_copy(self):
        for n in (1, 3, 4):
            self.feed.record_cache(vid(n), "cached", size=100, path=f"{n}.mp4")
        self.feed.set_state(vid(1), "watched")            # просмотренное ждёт решения
        self.feed.set_state(vid(3), "dismissed")          # «Удалить» — копию сразу
        self.assertEqual([d["video_id"] for d in self.feed.cache_deletions()], [vid(3)])
        self.feed.mark_older(vid(4), state="dismissed", inclusive=True)
        self.assertEqual({d["video_id"] for d in self.feed.cache_deletions()}, {vid(3), vid(4)})
        self.assertEqual(self.feed.get(vid(1))["cache"], "cached")

    def test_cached_items_undecided_first(self):
        for n in (1, 3, 4):
            self.feed.record_cache(vid(n), "cached", size=n * 100)
        self.feed.set_state(vid(4), "watched")
        self.assertEqual([i["video_id"] for i in self.feed.cached_items()],
                         [vid(4), vid(1), vid(3)])
        self.assertEqual(self.feed.cache_summary(),
                         {"count": 3, "bytes": 800, "undecided": 1})
        # «В архив» — не «ждёт решения»: решение уже принято.
        self.feed.set_state(vid(1), "archived")
        self.assertEqual(self.feed.cache_summary()["undecided"], 1)
        self.assertNotIn(vid(1), [i["video_id"] for i in self.feed.items()])

    def test_history_latest_decision_first(self):
        self.feed.set_state(vid(1), "watched")
        self.feed.set_state(vid(3), "dismissed")
        self.feed.set_state(vid(2), "archived")           # Shorts — тоже здесь
        for n, at in ((1, 10.0), (3, 30.0), (2, 20.0)):
            self.conn.execute("UPDATE feed SET state_at = ? WHERE video_id = ?",
                              (at, vid(n)))
        self.feed.record_cache(vid(1), "cached", size=500)
        history = self.feed.history()
        self.assertEqual([i["video_id"] for i in history], [vid(3), vid(2), vid(1)])
        self.assertEqual((history[2]["cache"], history[2]["cache_bytes"]), ("cached", 500))
        self.assertTrue(history[1]["is_short"])
        self.assertEqual(len(self.feed.history(limit=1)), 1)
        # Вернул в ленту — из истории ушёл.
        self.feed.set_state(vid(3), "new")
        self.assertNotIn(vid(3), [i["video_id"] for i in self.feed.history()])


class CacheDeletionsWaitTest(unittest.IsolatedAsyncioTestCase):
    """Длинный опрос агента: «Удалить с ПК» доходит до него сразу."""

    async def asyncSetUp(self):
        self.conn = sqlite3.connect(":memory:")
        self.feed = Feed(self.conn)
        self.feed.subscribe(CH, "Канал")
        self.feed.add_entries([entry(1, 100), entry(2, 200)])
        for n in (1, 2):
            self.feed.record_cache(vid(n), "cached", size=10, path=f"{n}.mp4")

    async def asyncTearDown(self):
        self.conn.close()

    async def test_answers_at_once_when_something_waits(self):
        self.feed.request_cache_delete(vid(1))
        items = await asyncio.wait_for(self.feed.wait_cache_deletions(30), 1)
        self.assertEqual([i["video_id"] for i in items], [vid(1)])

    async def test_wakes_up_on_delete_request(self):
        waiter = asyncio.create_task(self.feed.wait_cache_deletions(30))
        await asyncio.sleep(0.05)
        self.assertFalse(waiter.done())
        self.feed.request_cache_delete(vid(2))
        items = await asyncio.wait_for(waiter, 1)
        self.assertEqual([i["video_id"] for i in items], [vid(2)])

    async def test_not_on_pc_does_not_wake(self):
        waiter = asyncio.create_task(self.feed.wait_cache_deletions(0.3))
        await asyncio.sleep(0.05)
        self.assertIsNone(self.feed.request_cache_delete(vid(9)))
        self.assertEqual(await asyncio.wait_for(waiter, 1), [])

    async def test_empty_after_timeout(self):
        started = time.monotonic()
        self.assertEqual(await self.feed.wait_cache_deletions(0.1), [])
        self.assertGreaterEqual(time.monotonic() - started, 0.09)
