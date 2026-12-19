import json
import tempfile
import unittest
import zipfile
from datetime import datetime, timezone
from pathlib import Path

from ytarchive import takeout

CH1 = "UC" + "a" * 22
CH2 = "UC" + "b" * 22

SUBS_EN = (
    "\ufeffChannel Id,Channel Url,Channel Title\n"
    f"{CH1},http://www.youtube.com/channel/{CH1},Первый канал\n"
    f"{CH2},http://www.youtube.com/channel/{CH2},\"Второй, с запятой\"\n"
    "\n"
)
SUBS_RU = (
    "Идентификатор канала,URL канала,Название канала\n"
    f"{CH1},http://www.youtube.com/channel/{CH1},Первый канал\n"
)
# Таблица комментариев: в начале строк тоже бывает id канала — свой.
COMMENTS = (
    "Comment ID,Channel ID,Comment Create Timestamp,Video ID,Comment Text\n"
    f"Ugxyz,{CH1},2024-01-01T00:00:00Z,AAAAAAAAAA1,привет\n"
)


def history_event(video_id: str | None, time: str, *, ad: bool = False,
                  ad_text: str = "From Google Ads") -> dict:
    event = {
        "header": "YouTube",
        "title": "Watched something",
        "time": time,
        "products": ["YouTube"],
        "activityControls": ["YouTube watch history"],
    }
    if video_id:
        event["titleUrl"] = f"https://www.youtube.com/watch?v\u003d{video_id}"
        event["subtitles"] = [{"name": "Канал",
                               "url": f"https://www.youtube.com/channel/{CH1}"}]
    if ad:
        event["details"] = [{"name": ad_text}]
    return event


HISTORY_JSON = json.dumps([
    history_event("AAAAAAAAAA1", "2024-05-01T10:00:00.123Z"),
    history_event("AAAAAAAAAA1", "2025-02-01T10:00:00Z"),   # пересмотр
    history_event("AAAAAAAAAA2", "2023-01-01T00:00:00Z"),
    history_event("AAAAAAAAAA3", "2024-01-01T00:00:00Z", ad=True),
    # Так помечена реклама в русской выгрузке.
    history_event("AAAAAAAAAA6", "2024-01-01T00:00:00Z", ad=True,
                  ad_text="Из рекламы Google"),
    history_event(None, "2024-01-01T00:00:00Z"),            # удалённый ролик
], ensure_ascii=False)

HISTORY_HTML = """<html><body><div class="mdl-grid">
<div class="outer-cell mdl-cell mdl-cell--12-col mdl-shadow--2dp"><div class="mdl-grid">
<div class="header-cell mdl-cell mdl-cell--12-col"><p class="mdl-typography--title">YouTube<br></p></div>
<div class="content-cell mdl-cell mdl-cell--6-col mdl-typography--body-1">Вы посмотрели&nbsp;<a href="https://www.youtube.com/watch?v=AAAAAAAAAA4">Ролик</a><br><a href="https://www.youtube.com/channel/UCaaaaaaaaaaaaaaaaaaaaaa">Канал</a><br>1 мая 2024 г., 13:00:00 EEST<br></div>
</div></div>
<div class="outer-cell mdl-cell mdl-cell--12-col mdl-shadow--2dp"><div class="mdl-grid">
<div class="content-cell mdl-cell mdl-cell--6-col mdl-typography--body-1">Watched&nbsp;<a href="https://www.youtube.com/watch?v=AAAAAAAAAA5">Реклама</a><br></div>
<div class="content-cell mdl-cell mdl-cell--12-col mdl-typography--caption"><b>Details:</b><br>&emsp;From Google Ads<br></div>
</div></div>
<div class="outer-cell mdl-cell mdl-cell--12-col mdl-shadow--2dp"><div class="mdl-grid">
<div class="content-cell mdl-cell mdl-cell--6-col mdl-typography--body-1">Просмотрено видео&nbsp;<a href="https://www.youtube.com/watch?v=AAAAAAAAAA7">Реклама</a><br></div>
<div class="content-cell mdl-cell mdl-cell--12-col mdl-typography--caption"><b>Подробности:</b><br>&emsp;Из рекламы Google<br></div>
</div></div>
</div></body></html>"""


class SubscriptionsTest(unittest.TestCase):
    def test_english(self):
        subs = takeout.parse_subscriptions_csv(SUBS_EN.lstrip("\ufeff"))
        self.assertEqual(subs, {CH1: "Первый канал", CH2: "Второй, с запятой"})

    def test_russian_header(self):
        self.assertEqual(takeout.parse_subscriptions_csv(SUBS_RU),
                         {CH1: "Первый канал"})

    def test_other_tables_ignored(self):
        self.assertEqual(takeout.parse_subscriptions_csv(COMMENTS), {})


class HistoryTest(unittest.TestCase):
    def test_json(self):
        watched = takeout.parse_history_json(HISTORY_JSON)
        self.assertEqual(set(watched), {"AAAAAAAAAA1", "AAAAAAAAAA2"})
        self.assertEqual(
            watched["AAAAAAAAAA1"],
            datetime(2025, 2, 1, 10, tzinfo=timezone.utc).timestamp(),
        )

    def test_json_not_history(self):
        self.assertEqual(takeout.parse_history_json('{"a": 1}'), {})
        self.assertEqual(takeout.parse_history_json("не json"), {})

    def test_html_skips_ads(self):
        self.assertEqual(takeout.parse_history_html(HISTORY_HTML),
                         {"AAAAAAAAAA4": None})


class LoadTest(unittest.TestCase):
    def test_zip_with_russian_folders(self):
        with tempfile.TemporaryDirectory() as tmp:
            archive = Path(tmp) / "takeout-20261219T000000Z-001.zip"
            base = "Takeout/YouTube и YouTube Music"
            with zipfile.ZipFile(archive, "w") as zf:
                zf.writestr(f"{base}/подписки/подписки.csv", SUBS_EN)
                zf.writestr(f"{base}/история/история просмотра.json", HISTORY_JSON)
                zf.writestr(f"{base}/история/история поиска.html",
                            '<div class="outer-cell">Искали&nbsp;'
                            '<a href="https://www.youtube.com/results?search_query=x">x</a></div>')
                zf.writestr(f"{base}/комментарии/комментарии.csv", COMMENTS)
                zf.writestr("Takeout/archive_browser.html", "<html></html>")

            data = takeout.load([archive])

        self.assertEqual(set(data.subscriptions), {CH1, CH2})
        self.assertEqual(set(data.watched), {"AAAAAAAAAA1", "AAAAAAAAAA2"})
        self.assertEqual(len(data.files), 2)

    def test_several_files_merge(self):
        with tempfile.TemporaryDirectory() as tmp:
            json_path = Path(tmp) / "watch-history.json"
            json_path.write_text(HISTORY_JSON, encoding="utf-8")
            html_path = Path(tmp) / "watch-history.html"
            html_path.write_text(HISTORY_HTML, encoding="utf-8")
            data = takeout.load([json_path, html_path])
        self.assertEqual(set(data.watched),
                         {"AAAAAAAAAA1", "AAAAAAAAAA2", "AAAAAAAAAA4"})


if __name__ == "__main__":
    unittest.main()
