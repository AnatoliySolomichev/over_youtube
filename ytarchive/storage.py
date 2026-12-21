"""Раскладка файлов на диске.

Структура:

    Канал/
      2026-03-14 — Название ролика [dQw4w9WgXcQ]/
        2026-03-14 — Название ролика.mp4
        cover.jpg / folder.jpg / .directory
        subs.ru.srt, subs.en.srt
        transcript.ru.txt, transcript.en.txt
        chapters.md
        notes.md
        description.txt
        info.json

Дата в начале имени папки сортирует ролики хронологически без вникания
в названия. ID в скобках переживает переименования и позволяет и через год
восстановить исходную ссылку — по нему же работает проверка «уже качал».
"""

from __future__ import annotations

import json
import re
import shutil
from dataclasses import dataclass
from datetime import datetime
from pathlib import Path

# Символы, недопустимые в именах файлов на распространённых ФС.
# Внешний диск может оказаться NTFS/exFAT, поэтому режем по их правилам,
# а не по более мягким правилам ext4.
_FORBIDDEN = re.compile(r'[<>:"/\\|?*\x00-\x1f]')
_DOTS = re.compile(r"\.+$")

# Ограничение на компонент пути. Оставляем запас под суффиксы вроде
# «.transcript.ru.txt» и под путь самого архива.
_MAX_COMPONENT = 120


def sanitize(name: str, *, max_len: int = _MAX_COMPONENT) -> str:
    """Делает из произвольного названия безопасное имя файла."""
    name = _FORBIDDEN.sub("", name or "")
    name = name.replace("\n", " ").strip()
    name = re.sub(r"\s+", " ", name)
    # Windows не переваривает точку в конце имени.
    name = _DOTS.sub("", name)
    if len(name) > max_len:
        name = name[:max_len].rstrip(" .,-—")
    return name or "без названия"


def format_date(upload_date: str | None) -> str:
    """20091025 → 2009-10-25."""
    if not upload_date or len(upload_date) != 8:
        return "0000-00-00"
    try:
        return datetime.strptime(upload_date, "%Y%m%d").strftime("%Y-%m-%d")
    except ValueError:
        return "0000-00-00"


@dataclass(frozen=True)
class Layout:
    """Куда для этого ролика складывать файлы."""

    root: Path
    channel_dir: str
    video_dir: str
    stem: str

    @property
    def relative(self) -> Path:
        return Path(self.channel_dir) / self.video_dir

    @property
    def path(self) -> Path:
        return self.root / self.relative


def layout_for(info: dict, root: Path) -> Layout:
    channel = sanitize(info.get("channel") or info.get("uploader") or "Без канала")
    title = sanitize(info.get("title") or "Без названия", max_len=90)
    date = format_date(info.get("upload_date"))
    vid = info.get("id") or "unknown"
    return Layout(
        root=root,
        channel_dir=channel,
        video_dir=f"{date} — {title} [{vid}]",
        stem=f"{date} — {title}",
    )


# --- транскрипты -----------------------------------------------------

_SRT_INDEX = re.compile(r"^\d+$")
_SRT_TIME = re.compile(r"^\d{2}:\d{2}:\d{2},\d{3} -->")
_SRT_TAGS = re.compile(r"<[^>]+>")


def srt_to_text(srt_path: Path) -> str:
    """Превращает .srt в сплошной текст для чтения и поиска.

    Убирает номера, таймкоды и разметку, склеивает разорванные по строкам
    предложения и выбрасывает подряд идущие повторы — автосубтитры YouTube
    любят дублировать строку в соседних блоках.
    """
    lines: list[str] = []
    for raw in srt_path.read_text(encoding="utf-8", errors="replace").splitlines():
        line = raw.strip()
        if not line or _SRT_INDEX.match(line) or _SRT_TIME.match(line):
            continue
        line = _SRT_TAGS.sub("", line).strip()
        if line and (not lines or lines[-1] != line):
            lines.append(line)

    text = " ".join(lines)
    text = re.sub(r"\s+", " ", text).strip()
    # Абзацы по границам предложений — сплошную простыню читать невозможно.
    text = re.sub(r"(?<=[.!?…])\s+(?=[А-ЯЁA-Z])", "\n\n", text)
    return text


def transcript_label(srt: Path) -> str:
    """Имя дорожки по имени файла субтитров.

    «subs.ru.srt» → «ru» (авторские), «auto.ru.srt» → «ru.auto» (машинные).
    Оба варианта держим рядом, поэтому имена не должны совпадать.
    """
    kind, _, lang = srt.stem.partition(".")
    lang = lang or "unknown"
    return f"{lang}.auto" if kind == "auto" else lang


def write_transcripts(subs: list[Path], dest: Path) -> list[Path]:
    """Для каждого .srt кладёт рядом .txt со сплошным текстом."""
    written: list[Path] = []
    for srt in subs:
        text = srt_to_text(srt)
        if not text:
            continue
        target = dest / f"transcript.{transcript_label(srt)}.txt"
        target.write_text(text, encoding="utf-8")
        written.append(target)
    return written


# --- главы ------------------------------------------------------------


def _hhmmss(seconds: float) -> str:
    total = int(seconds)
    h, rem = divmod(total, 3600)
    m, s = divmod(rem, 60)
    return f"{h}:{m:02d}:{s:02d}" if h else f"{m}:{s:02d}"


def write_chapters(info: dict, dest: Path) -> Path | None:
    """Складывает главы автора в chapters.md с кликабельными таймкодами.

    Берём готовые chapters из метаданных, а не парсим таймкоды из описания:
    YouTube уже распознал их сам и отдаёт с точными секундами.
    """
    chapters = info.get("chapters") or []
    if not chapters:
        return None

    vid = info.get("id")
    lines = [f"# Главы — {info.get('title', '')}".rstrip(), ""]
    for ch in chapters:
        start = int(ch.get("start_time") or 0)
        title = (ch.get("title") or "").strip()
        link = f"https://youtu.be/{vid}?t={start}" if vid else ""
        lines.append(f"- [{_hhmmss(start)}]({link}) — {title}")

    target = dest / "chapters.md"
    target.write_text("\n".join(lines) + "\n", encoding="utf-8")
    return target


# --- обложка и иконка папки ------------------------------------------


def install_cover(thumbnail: Path | None, dest: Path) -> None:
    """Раскладывает обложку и делает её иконкой папки.

    .directory работает в Dolphin (KDE) и лежит внутри самой папки, поэтому
    переезжает на внешний диск вместе с ней и там продолжает работать.
    folder.jpg — то же самое для Windows, Jellyfin и Kodi.
    """
    if not thumbnail or not thumbnail.exists():
        return

    cover = dest / "cover.jpg"
    if thumbnail != cover:
        shutil.copy2(thumbnail, cover)
        thumbnail.unlink(missing_ok=True)
    shutil.copy2(cover, dest / "folder.jpg")

    (dest / ".directory").write_text(
        "[Desktop Entry]\nIcon=./cover.jpg\n", encoding="utf-8"
    )


# --- описание и метаданные -------------------------------------------


def write_description(info: dict, dest: Path) -> None:
    desc = (info.get("description") or "").strip()
    if desc:
        (dest / "description.txt").write_text(desc + "\n", encoding="utf-8")


def write_info(info: dict, dest: Path) -> None:
    """Полные метаданные. Пригодятся, если позже понадобится то, что
    сейчас не сохраняем."""
    slim = {
        k: v
        for k, v in info.items()
        # Форматы занимают сотни килобайт и через год бесполезны:
        # ссылки в них протухают за часы.
        if k not in {"formats", "requested_formats", "thumbnails", "automatic_captions", "subtitles"}
    }
    (dest / "info.json").write_text(
        json.dumps(slim, ensure_ascii=False, indent=2, default=str),
        encoding="utf-8",
    )


# --- заметки пользователя --------------------------------------------


def write_notes(
    dest: Path,
    *,
    comment: str,
    tag_list: list[str],
    url: str,
    title: str,
    updated: float | None = None,
) -> Path:
    """Пишет notes.md — твой комментарий и теги рядом с видео.

    Перезаписывается при каждой правке заметки в приложении, даже когда
    ролик давно скачан, поэтому файл всегда отражает последнюю версию.
    """
    stamp = datetime.fromtimestamp(updated).strftime("%Y-%m-%d %H:%M") if updated else ""
    lines = [f"# {title}".rstrip(), ""]
    if url:
        lines += [url, ""]
    if tag_list:
        lines += [" ".join(f"#{t}" for t in tag_list), ""]
    if comment:
        lines += [comment, ""]
    if stamp:
        lines += ["---", f"Комментарий обновлён: {stamp}", ""]

    target = dest / "notes.md"
    target.write_text("\n".join(lines), encoding="utf-8")
    return target


# --- размеры ----------------------------------------------------------


def dir_size(path: Path) -> int:
    if not path.exists():
        return 0
    return sum(f.stat().st_size for f in path.rglob("*") if f.is_file())


def human_bytes(size: float) -> str:
    for unit in ("Б", "КБ", "МБ", "ГБ", "ТБ"):
        if abs(size) < 1024 or unit == "ТБ":
            return f"{size:.0f} {unit}" if unit in ("Б", "КБ") else f"{size:.1f} {unit}"
        size /= 1024
    return f"{size:.1f} ТБ"
