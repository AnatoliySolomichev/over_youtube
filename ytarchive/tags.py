"""Разбор и канонизация хештегов.

Почему теги в Telegram расходятся между устройствами и «слетают»:

1. Разные клиенты (Desktop / Android / iOS) присылают текст в разных формах
   нормализации Unicode. Кириллическое «й» бывает одним символом U+0439,
   а бывает «и» + U+0306. Выглядят одинаково, а как строки не равны —
   поиск по такому тегу находит только часть сообщений.
2. Клавиатуры вставляют невидимые символы: zero-width joiner, variation
   selector, неразрывный пробел. Тег визуально тот же, строка другая.
3. Границу тега клиенты определяют по-разному. Дефис в «#нон-фикшн» один
   клиент считает частью тега, другой обрывает тег на дефисе — так теги
   и «слетают».
4. Регистр: «#Наука» и «#наука» — разные строки.

Поэтому мы не берём готовые entities из Telegram, а разбираем сырой текст
сами. Результат тогда одинаков независимо от того, с какого устройства
отправлено сообщение.
"""

from __future__ import annotations

import re
import unicodedata
from difflib import SequenceMatcher

# Кандидат в теги: решётка и всё до пробела или следующей решётки.
# Какие из кандидатов настоящие, решает _accept() — одной регуляркой это
# не выражается, см. комментарий там.
_TAG_RE = re.compile(r"#([^\s#]+)", re.UNICODE)

# Символы, невидимые глазу, но ломающие сравнение строк.
_INVISIBLE = dict.fromkeys(
    [
        0x00A0,  # неразрывный пробел
        0x200B,  # zero-width space
        0x200C,  # zero-width non-joiner
        0x200D,  # zero-width joiner
        0x2060,  # word joiner
        0xFE0E,  # variation selector-15
        0xFE0F,  # variation selector-16
        0xFEFF,  # BOM
    ]
)

# Что считаем допустимым внутри тега после нормализации.
_ALLOWED = re.compile(r"[^\w]", re.UNICODE)

_TRANSLIT = str.maketrans(
    {
        "а": "a", "б": "b", "в": "v", "г": "g", "д": "d", "е": "e", "ё": "e",
        "ж": "zh", "з": "z", "и": "i", "й": "y", "к": "k", "л": "l", "м": "m",
        "н": "n", "о": "o", "п": "p", "р": "r", "с": "s", "т": "t", "у": "u",
        "ф": "f", "х": "h", "ц": "ts", "ч": "ch", "ш": "sh", "щ": "sch",
        "ъ": "", "ы": "y", "ь": "", "э": "e", "ю": "yu", "я": "ya",
    }
)


def normalize(tag: str) -> str:
    """Приводит тег к канонической форме.

    «#Нон-Фикшн», «#нон фикшн» и «#нон_фикшн» с любого устройства дают
    один и тот же «нон_фикшн».
    """
    tag = tag.lstrip("#")
    # NFKC схлопывает разные представления одного символа в одно.
    # Это главное, что чинит расхождение между устройствами.
    tag = unicodedata.normalize("NFKC", tag)
    tag = tag.translate(_INVISIBLE)
    tag = tag.strip().lower()
    # Разделители внутри тега — к одному виду.
    tag = re.sub(r"[\s\-‑‒–—]+", "_", tag)
    # Хвостовая пунктуация: «#наука.» → «наука».
    tag = _ALLOWED.sub("", tag)
    return tag.strip("_")


def _accept(text: str, start: int, prev_end: int) -> bool:
    """Решает, настоящий ли это тег.

    Решётка после буквы обычно частью тега не является — «C#» и «F#»
    это языки, а не теги. Но у слитной цепочки «#история#русь» вторая
    решётка тоже стоит после буквы, а Telegram считает её вторым тегом.
    Отличие в том, что цепочка начинается сразу за концом предыдущего
    тега, без единого символа между ними.
    """
    if start == 0 or start == prev_end:
        return True
    return not text[start - 1].isalnum()


def extract(text: str, *, do_normalize: bool = True) -> list[str]:
    """Достаёт теги из текста сообщения, сохраняя порядок и убирая повторы."""
    if not text:
        return []

    accepted: list[str] = []
    prev_end = -1
    for match in _TAG_RE.finditer(text):
        if not _accept(text, match.start(), prev_end):
            continue
        prev_end = match.end()
        accepted.append(match.group(1))

    out: list[str] = []
    seen: set[str] = set()
    for raw in accepted:
        tag = normalize(raw) if do_normalize else raw.lstrip("#")
        # Короткие числовые («#1», «#12») — это нумерация в тексте, не теги.
        # Год «#2024» тегом быть вполне может, поэтому режем только по длине.
        if not tag or tag in seen or (tag.isdigit() and len(tag) < 3):
            continue
        seen.add(tag)
        out.append(tag)
    return out


def strip_tags(text: str, *, keep_lines: bool = False) -> str:
    """Убирает теги из текста, оставляя только комментарий. keep_lines —
    абзацы остаются абзацами (для notes.md), иначе всё в одну строку."""
    if not keep_lines:
        return re.sub(r"\s+", " ", _TAG_RE.sub("", text or "")).strip()
    lines = (" ".join(_TAG_RE.sub("", line).split()) for line in (text or "").splitlines())
    return re.sub(r"\n{3,}", "\n\n", "\n".join(lines)).strip()


def replace_tag(text: str, old: str, new: str | None) -> str:
    """Меняет в тексте заметки тег old на new, как бы он ни был записан
    («#Лож», «#лож.» → «#ложь»); new=None — убирает тег. Остальной текст,
    переводы строк в том числе, не трогает: после слияния или удаления тега
    заметка читается так же, как её написал человек."""
    if not text or not old:
        return text
    parts: list[str] = []
    last = 0
    prev_end = -1
    for match in _TAG_RE.finditer(text):
        if not _accept(text, match.start(), prev_end):
            continue
        prev_end = match.end()
        if normalize(match.group(1)) != old:
            continue
        parts.append(text[last:match.start()])
        if new:
            parts.append(f"#{new}")
        last = match.end()
    if not parts:
        return text
    parts.append(text[last:])
    result = "".join(parts)
    if new is None:
        # Убранный тег оставляет двойные пробелы и пробелы в конце строк.
        lines = (re.sub(r"[ \t]{2,}", " ", line).strip() for line in result.splitlines())
        result = "\n".join(lines).strip()
    return result


def transliterate(tag: str) -> str:
    """Кириллица в латиницу — для имён файлов, если так удобнее."""
    return tag.translate(_TRANSLIT)


def find_similar(
    tag: str, known: list[str], *, threshold: float = 0.85, limit: int = 3
) -> list[tuple[str, float]]:
    """Ищет похожие теги среди уже использованных.

    Ловит опечатки: «програмирование» подскажет «программирование».
    Точное совпадение не возвращается — подсказывать нечего.
    """
    scored = [
        (other, ratio)
        for other in known
        if other != tag
        and (ratio := SequenceMatcher(None, tag, other).ratio()) >= threshold
    ]
    scored.sort(key=lambda item: item[1], reverse=True)
    return scored[:limit]


def similar_pairs(tags: list[str], *, threshold: float = 0.8) -> list[tuple[str, str]]:
    """Пары тегов, которые, возможно, стоит слить: похожие написанием
    («антисоветизм» — «антисоветчик») или один — начало другого
    («конспирология» — «конспирология_теория_заговора»). Решает человек:
    пары только подсказка."""
    pairs = []
    ordered = sorted(set(tags))
    for i, a in enumerate(ordered):
        for b in ordered[i + 1:]:
            short, long_ = sorted((a, b), key=len)
            prefix = len(short) >= 5 and long_.startswith(short)
            if prefix or SequenceMatcher(None, a, b).ratio() >= threshold:
                pairs.append((a, b))
    return pairs
