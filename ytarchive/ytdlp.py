"""Обёртка над yt-dlp.

Что здесь важного и почему именно так (проверено на живом YouTube в 2026):

* Нужен JS-рантайм — и именно deno. Без него часть форматов не извлекается,
  а сам yt-dlp пишет, что извлечение без рантайма устарело. node не подходит,
  yt-dlp его не принимает.
* Нужен curl-cffi для impersonation, иначе YouTube отвечает 429 и 403.
  Версия строго <0.14: свежие yt-dlp помечает как unsupported и игнорирует.
* Нужен PO token provider, иначе субтитров нет вообще — YouTube прямо пишет
  «Subtitles for these languages are missing: en, ru». Он же чинит 403 на
  видеоданных: с ним работает клиент по умолчанию, без него приходилось
  подбирать player_client вручную.
* Субтитры качаются отдельным вызовом. Если просить их вместе с видео, то
  сбой на субтитрах (а 429 там ловится легко) роняет всю загрузку целиком,
  и видео тоже не скачивается.
"""

from __future__ import annotations

import logging
from collections.abc import Callable
from dataclasses import dataclass
from pathlib import Path

from yt_dlp import YoutubeDL, parse_options

from .config import Config

log = logging.getLogger(__name__)


class DownloadError(RuntimeError):
    pass


@dataclass(frozen=True)
class FormatOption:
    """Профиль, доступный для конкретного ролика, с оценкой размера."""

    profile: str
    label: str
    size_bytes: int | None

    @property
    def human_size(self) -> str:
        if self.size_bytes is None:
            return "размер неизвестен"
        if self.size_bytes == 0:
            return "без медиа"
        mb = self.size_bytes / 1024**2
        if mb >= 1024:
            return f"{mb / 1024:.1f} ГБ"
        return f"{mb:.0f} МБ"


class _QuietLogger:
    """yt-dlp пишет в stdout; уводим в logging, чтобы не забивать вывод."""

    def debug(self, msg: str) -> None:
        if not msg.startswith("[debug] "):
            log.debug(msg)

    def info(self, msg: str) -> None:
        log.debug(msg)

    def warning(self, msg: str) -> None:
        log.warning(msg)

    def error(self, msg: str) -> None:
        log.error(msg)


def _base_args(cfg: Config) -> list[str]:
    args = [
        "--no-progress",
        "--no-playlist",
        "--sleep-requests", str(cfg.download.sleep_requests),
        "--retries", str(cfg.download.retries),
        "--extractor-args",
        f"youtubepot-bgutilhttp:base_url={cfg.tools.pot_provider_url}",
    ]
    if cfg.tools.deno:
        args += ["--js-runtimes", f"deno:{cfg.tools.deno}"]
    return args


def _opts(cfg: Config, extra: list[str]) -> dict:
    parsed = parse_options(_base_args(cfg) + extra)
    opts = parsed.ydl_opts
    opts["logger"] = _QuietLogger()
    opts["noprogress"] = True
    return opts


def probe(url: str, cfg: Config) -> dict:
    """Метаданные ролика без скачивания: название, канал, главы, форматы."""
    opts = _opts(cfg, ["--skip-download", "--ignore-no-formats-error"])
    with YoutubeDL(opts) as ydl:
        info = ydl.extract_info(url, download=False)
    if not info:
        raise DownloadError(f"Не удалось получить данные о ролике: {url}")
    if info.get("_type") == "playlist":
        entries = [e for e in (info.get("entries") or []) if e]
        if not entries:
            raise DownloadError(f"Пустой плейлист: {url}")
        info = entries[0]
    return info


def _selector_size(info: dict, selector: str, cfg: Config) -> int | None:
    """Оценивает вес того, что выберет селектор формата.

    Считаем через сам yt-dlp, чтобы оценка совпадала с тем, что реально
    скачается, а не расходилась с ней из-за своей копии логики выбора.
    """
    if not selector:
        return 0
    try:
        with YoutubeDL(_opts(cfg, ["-f", selector])) as ydl:
            selected = ydl.build_format_selector(selector)({
                "formats": info.get("formats") or [],
                "incomplete_formats": {},
            })
            total = 0
            for fmt in selected:
                size = fmt.get("filesize") or fmt.get("filesize_approx")
                if not size:
                    # Составной формат: суммируем части.
                    parts = fmt.get("requested_formats") or []
                    size = sum(
                        p.get("filesize") or p.get("filesize_approx") or 0
                        for p in parts
                    )
                total += size or 0
            return total or None
    except Exception as exc:  # селектор может не подойти к этому ролику
        log.debug("оценка размера для %r не удалась: %s", selector, exc)
        return None


def available_options(info: dict, cfg: Config) -> list[FormatOption]:
    """Профили, применимые к этому ролику, с оценкой веса.

    Размер показывается на кнопках, чтобы выбор качества был осознанным:
    видно, что 720p весит вчетверо больше 360p, а звук — в десять раз меньше.
    """
    out: list[FormatOption] = []
    for name, selector in cfg.download.profiles.items():
        if name == "text" or not selector:
            out.append(FormatOption(name, "только текст", 0))
            continue
        size = _selector_size(info, selector, cfg)
        if size is None and name != cfg.download.default_profile:
            continue  # этого качества у ролика нет
        out.append(FormatOption(name, name, size))
    return out


def download_media(
    url: str,
    profile: str,
    dest: Path,
    cfg: Config,
    *,
    filename_stem: str,
    progress: Callable[[dict], None] | None = None,
) -> dict:
    """Качает видео или аудио в dest. Возвращает info ролика."""
    selector = cfg.download.profiles.get(profile)
    if selector is None:
        raise DownloadError(f"Неизвестный профиль: {profile}")
    if not selector:
        return probe(url, cfg)  # профиль «только текст»

    dest.mkdir(parents=True, exist_ok=True)
    args = ["-f", selector, "-o", str(dest / f"{filename_stem}.%(ext)s")]

    if profile == "audio":
        # Обложка и теги внутрь файла — чтобы плеер показывал их сам.
        args += ["--embed-thumbnail", "--embed-metadata"]
    else:
        args += ["--merge-output-format", "mp4", "--embed-metadata"]

    opts = _opts(cfg, args)
    # По умолчанию yt-dlp глотает ошибку скачивания и возвращает метаданные,
    # будто всё прошло: при 403 в архиве оставалась папка без видео, а задание
    # считалось выполненным. Пусть падает — тогда видно «Не скачалось».
    opts["ignoreerrors"] = False
    if progress:
        opts["progress_hooks"] = [progress]

    with YoutubeDL(opts) as ydl:
        info = ydl.extract_info(url, download=True)
    if not info:
        raise DownloadError(f"Скачивание не удалось: {url}")
    return info


def download_subtitles(url: str, dest: Path, cfg: Config) -> list[Path]:
    """Качает субтитры и конвертирует в srt.

    Отдельно от видео сознательно: ошибка на субтитрах не должна отменять
    уже идущую загрузку самого ролика.

    Авторские и машинные качаются двумя проходами, потому что yt-dlp даёт
    им одинаковые имена файлов — в один проход машинные молча затирают
    авторские. Держим оба: авторские литературнее и часто сокращены,
    машинные дословны и потому лучше ищутся.
    """
    dest.mkdir(parents=True, exist_ok=True)
    langs = ",".join(cfg.download.subtitle_langs)
    common = [
        "--skip-download",
        "--ignore-no-formats-error",
        # Без этого 429 на одном языке отменяет и все остальные языки прохода.
        "--ignore-errors",
        "--convert-subs", "srt",
    ]

    passes: list[tuple[list[str], str]] = [
        (["--write-subs", "--sub-langs", langs], "subs")
    ]
    if cfg.download.allow_auto_subs:
        # Суффикс -orig добавляет машинную дорожку на языке оригинала:
        # для русскоязычного ролика это дословная русская расшифровка.
        auto_langs = ",".join(
            [langs] + [f"{lang}-orig" for lang in cfg.download.subtitle_langs]
        )
        passes.append(
            (["--write-auto-subs", "--sub-langs", auto_langs], "auto")
        )

    for extra, stem in passes:
        args = common + extra + ["-o", str(dest / f"{stem}.%(ext)s")]
        try:
            with YoutubeDL(_opts(cfg, args)) as ydl:
                ydl.extract_info(url, download=True)
        except Exception as exc:
            log.warning("субтитры (%s) не скачались для %s: %s", stem, url, exc)

    return sorted(dest.glob("subs.*.srt")) + sorted(dest.glob("auto.*.srt"))


def download_thumbnail(
    url: str, dest: Path, cfg: Config, *, filename_stem: str
) -> Path | None:
    """Качает обложку и конвертирует в jpg."""
    dest.mkdir(parents=True, exist_ok=True)
    args = [
        "--skip-download",
        "--ignore-no-formats-error",
        "--write-thumbnail",
        "--convert-thumbnails", "jpg",
        "-o", str(dest / f"{filename_stem}.%(ext)s"),
    ]
    try:
        with YoutubeDL(_opts(cfg, args)) as ydl:
            ydl.extract_info(url, download=True)
    except Exception as exc:
        log.warning("обложка не скачалась для %s: %s", url, exc)
        return None

    found = sorted(dest.glob(f"{filename_stem}*.jpg"))
    return found[0] if found else None
