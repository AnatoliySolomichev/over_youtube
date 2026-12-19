import unittest
from datetime import datetime, timezone

from ytarchive import rss

CHANNEL = "UC" + "a" * 22


def entry_xml(video_id: str, title: str, published: str, *, short: bool = False) -> str:
    link = (f"https://www.youtube.com/shorts/{video_id}" if short
            else f"https://www.youtube.com/watch?v={video_id}")
    return f"""
 <entry>
  <id>yt:video:{video_id}</id>
  <yt:videoId>{video_id}</yt:videoId>
  <yt:channelId>{CHANNEL}</yt:channelId>
  <title>{title}</title>
  <link rel="alternate" href="{link}"/>
  <author>
   <name>Тестовый канал</name>
   <uri>https://www.youtube.com/channel/{CHANNEL}</uri>
  </author>
  <published>{published}</published>
  <updated>2026-12-19T10:45:06+00:00</updated>
  <media:group>
   <media:title>{title}</media:title>
   <media:thumbnail url="https://i2.ytimg.com/vi/{video_id}/hqdefault.jpg" width="480" height="360"/>
   <media:description>Описание</media:description>
  </media:group>
 </entry>"""


def feed_xml(*entries: str) -> str:
    # Так выглядит настоящая лента: у самой ленты channelId без «UC»,
    # у роликов — полный.
    return f"""<?xml version="1.0" encoding="UTF-8"?>
<feed xmlns:yt="http://www.youtube.com/xml/schemas/2015" xmlns:media="http://search.yahoo.com/mrss/" xmlns="http://www.w3.org/2005/Atom">
 <link rel="self" href="http://www.youtube.com/feeds/videos.xml?channel_id={CHANNEL}"/>
 <id>yt:channel:{CHANNEL[2:]}</id>
 <yt:channelId>{CHANNEL[2:]}</yt:channelId>
 <title>Тестовый канал</title>
 <link rel="alternate" href="https://www.youtube.com/channel/{CHANNEL}"/>
 <published>2015-01-01T00:00:00+00:00</published>
{''.join(entries)}
</feed>"""


class ParseTest(unittest.TestCase):
    def test_entries(self):
        result = rss.parse(feed_xml(
            entry_xml("AAAAAAAAAA1", "Обычный &amp; длинный", "2026-12-19T02:11:29+00:00"),
            entry_xml("AAAAAAAAAA2", "Короткий", "2026-12-18T10:00:00+00:00", short=True),
        ))
        self.assertEqual(result.title, "Тестовый канал")
        self.assertEqual([e.video_id for e in result.entries],
                         ["AAAAAAAAAA1", "AAAAAAAAAA2"])

        first, second = result.entries
        self.assertEqual(first.channel_id, CHANNEL)
        self.assertEqual(first.channel_title, "Тестовый канал")
        self.assertEqual(first.title, "Обычный & длинный")
        self.assertEqual(
            first.published_at,
            datetime(2026, 12, 19, 2, 11, 29, tzinfo=timezone.utc).timestamp(),
        )
        self.assertFalse(first.is_short)
        self.assertTrue(second.is_short)

    def test_empty_channel_keeps_title(self):
        result = rss.parse(feed_xml())
        self.assertEqual(result.title, "Тестовый канал")
        self.assertEqual(result.entries, [])

    def test_garbage(self):
        with self.assertRaises(Exception):
            rss.parse("<html>not a feed")


if __name__ == "__main__":
    unittest.main()
