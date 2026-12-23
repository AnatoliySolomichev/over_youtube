import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest import mock

from yt_dlp.extractor.youtube._base import YoutubeBaseInfoExtractor
from yt_dlp.utils import DownloadError

from ytarchive import ytdlp

URL = "https://www.youtube.com/watch?v=-9hytz59YA4"
BLOCK = ("[youtube] -9hytz59YA4: Video unavailable. This content is not "
         "available on this country domain due to a legal complaint.")


def make_cfg(fallback: str = "US") -> SimpleNamespace:
    return SimpleNamespace(
        download=SimpleNamespace(
            fallback_country=fallback, sleep_requests=0, retries=1,
            profiles={"360p": "b"}, default_profile="360p",
        ),
        tools=SimpleNamespace(pot_provider_url="http://127.0.0.1:4416", deno=None),
    )


class FakeYoutubeDL:
    """YouTube, закрывший ролик в нашей стране: отдаёт его только запросу
    от имени другой страны."""

    calls: list = []

    def __init__(self, opts):
        self.opts = opts

    def __enter__(self):
        return self

    def __exit__(self, *exc):
        return False

    def extract_info(self, url, download):
        country = self.opts.get(ytdlp._COUNTRY_OPT)
        FakeYoutubeDL.calls.append(country)
        if country:
            return {"id": "-9hytz59YA4", "formats": [{"format_id": "18"}]}
        if self.opts.get("ignore_no_formats_error"):
            self.opts["logger"].warning(BLOCK.split(": ", 1)[1])
            return {"id": "-9hytz59YA4", "formats": []}
        raise DownloadError("ERROR: " + BLOCK)


class FallbackCountryTest(unittest.TestCase):
    def setUp(self):
        ytdlp._country_for.clear()
        FakeYoutubeDL.calls = []
        patcher = mock.patch.object(ytdlp, "YoutubeDL", FakeYoutubeDL)
        patcher.start()
        self.addCleanup(patcher.stop)

    def test_probe_asks_again_and_remembers_the_country(self):
        info = ytdlp.probe(URL, make_cfg())
        self.assertEqual(len(info["formats"]), 1)
        self.assertEqual(FakeYoutubeDL.calls, [None, "US"])
        # Дальше по заданию — сразу от имени другой страны, без нового отказа.
        with tempfile.TemporaryDirectory() as tmp:
            ytdlp.download_media(URL, "360p", Path(tmp), make_cfg(), filename_stem="v")
        self.assertEqual(FakeYoutubeDL.calls, [None, "US", "US"])

    def test_download_error_is_retried_from_another_country(self):
        with tempfile.TemporaryDirectory() as tmp:
            info = ytdlp.download_media(URL, "360p", Path(tmp), make_cfg(), filename_stem="v")
        self.assertEqual(info["id"], "-9hytz59YA4")
        self.assertEqual(FakeYoutubeDL.calls, [None, "US"])

    def test_without_fallback_the_error_stays(self):
        with tempfile.TemporaryDirectory() as tmp, self.assertRaises(DownloadError):
            ytdlp.download_media(URL, "360p", Path(tmp), make_cfg(""), filename_stem="v")
        self.assertEqual(FakeYoutubeDL.calls, [None])

    def test_other_errors_are_not_retried(self):
        class Broken(FakeYoutubeDL):
            def extract_info(self, url, download):
                FakeYoutubeDL.calls.append(self.opts.get(ytdlp._COUNTRY_OPT))
                raise DownloadError("ERROR: HTTP Error 403: Forbidden")

        with mock.patch.object(ytdlp, "YoutubeDL", Broken), \
                tempfile.TemporaryDirectory() as tmp, self.assertRaises(DownloadError):
            ytdlp.download_media(URL, "360p", Path(tmp), make_cfg(), filename_stem="v")
        self.assertEqual(FakeYoutubeDL.calls, [None])


class CountryHookTest(unittest.TestCase):
    def fake_extractor(self, params):
        return SimpleNamespace(
            _downloader=SimpleNamespace(params=params),
            _preferred_lang=None,
            _get_default_ytcfg=lambda client: {"INNERTUBE_CONTEXT": {"client": {}}},
        )

    def test_country_goes_into_the_innertube_context(self):
        ytcfg = {"INNERTUBE_CONTEXT": {"client": {"clientName": "WEB", "gl": "UA"}}}
        ie = self.fake_extractor({ytdlp._COUNTRY_OPT: "US"})
        context = YoutubeBaseInfoExtractor._extract_context(ie, ytcfg)
        self.assertEqual(context["client"]["gl"], "US")
        self.assertEqual(context["client"]["hl"], "en")

    def test_without_country_nothing_changes(self):
        ytcfg = {"INNERTUBE_CONTEXT": {"client": {"clientName": "WEB", "gl": "UA"}}}
        context = YoutubeBaseInfoExtractor._extract_context(self.fake_extractor({}), ytcfg)
        self.assertEqual(context["client"]["gl"], "UA")


if __name__ == "__main__":
    unittest.main()
