"""Telegram-часть сервера: приём ссылок, кнопки, команды.

Работает на обычном Bot API. Отдельный клиент под твоим аккаунтом не нужен:
сервер всегда включён, поэтому не бывает ситуации «сообщение пришло, пока
бот не работал», ради которой пришлось бы вычитывать историю канала.
"""

from __future__ import annotations

import logging
import time
from datetime import datetime

from aiogram import Dispatcher, F
from aiogram.filters import Command
from aiogram.types import (
    CallbackQuery,
    InlineKeyboardButton,
    InlineKeyboardMarkup,
    Message,
)

from . import links, storage, tags as tagmod
from .config import Config
from .db import Database

log = logging.getLogger(__name__)


def quality_keyboard(task_id: int, options, default: str) -> InlineKeyboardMarkup:
    """Кнопки выбора качества с реальным весом каждого варианта.

    Вес показывается, чтобы выбор был осознанным: видно, что 720p вчетверо
    тяжелее 360p, а звук — вдесятеро легче.
    """
    rows = [
        [
            InlineKeyboardButton(
                text=(
                    f"{opt.label} · {opt.human_size}"
                    f"{' ✓' if opt.profile == default else ''}"
                    if opt.size_bytes is not None
                    else f"{opt.label}{' ✓' if opt.profile == default else ''}"
                ),
                callback_data=f"pick:{task_id}:{opt.profile}",
            )
        ]
        for opt in options
    ]
    rows.append(
        [InlineKeyboardButton(text="✖ Пропустить", callback_data=f"skip:{task_id}")]
    )
    return InlineKeyboardMarkup(inline_keyboard=rows)


class Notifier:
    def __init__(self, bot, chat_id: int):
        self.bot = bot
        self.chat_id = chat_id

    async def send(self, text: str, *, reply_to: int | None = None, markup=None):
        try:
            return await self.bot.send_message(
                self.chat_id,
                text,
                reply_to_message_id=reply_to,
                reply_markup=markup,
                disable_web_page_preview=True,
            )
        except Exception as exc:
            log.error("не удалось отправить сообщение: %s", exc)
            return None

    async def edit(self, message_id: int, text: str, markup=None):
        try:
            return await self.bot.edit_message_text(
                text,
                chat_id=self.chat_id,
                message_id=message_id,
                reply_markup=markup,
                disable_web_page_preview=True,
            )
        except Exception as exc:
            # «message is not modified» — обычное дело, не ошибка.
            log.debug("правка сообщения не прошла: %s", exc)
            return None


def _parse(text: str, cfg: Config, db: Database) -> tuple[str, list[str], list]:
    """Разбирает сообщение на комментарий, теги и ссылки."""
    found = links.extract(text)
    comment = tagmod.strip_tags(text)
    for _, url in found:
        comment = comment.replace(url, "")
    # Ссылка могла быть записана иначе, чем канонический вид.
    comment = " ".join(comment.split())

    raw_tags = tagmod.extract(text, do_normalize=cfg.tags.normalize)
    tag_list = [db.resolve_alias(t) for t in raw_tags]
    return comment, tag_list, found


def register_intake(dp: Dispatcher, cfg: Config, db: Database, notifier, offer):
    """Хендлеры приёма ссылок и правок комментариев.

    Правка обрабатывается отдельно от нового сообщения: менять комментарий
    во время просмотра можно сколько угодно раз, и это не должно ставить
    ролик в очередь заново.
    """

    async def _handle(message: Message, *, is_edit: bool) -> None:
        text = message.text or message.caption or ""
        if not text or text.startswith("/"):
            return

        comment, tag_list, found = _parse(text, cfg, db)
        if not found:
            return

        for vid, url in found:
            db.save_note(
                vid,
                text=comment,
                raw=text,
                tag_list=tag_list,
                message_id=message.message_id,
            )
            if is_edit:
                continue

            task_id = db.enqueue(
                url, video_id=vid, message_id=message.message_id
            )
            if task_id:
                await offer(task_id, url, message.message_id)

        if is_edit:
            log.info("обновлён комментарий к сообщению %s", message.message_id)
            # Тихо подтверждаем реакцией, чтобы не засорять канал.
            try:
                from aiogram.types import ReactionTypeEmoji

                await message.bot.set_message_reaction(
                    chat_id=message.chat.id,
                    message_id=message.message_id,
                    reaction=[ReactionTypeEmoji(emoji="✍")],
                )
            except Exception as exc:
                log.debug("реакцию поставить не вышло: %s", exc)

        if cfg.tags.suggest_similar:
            await _suggest_typos(notifier, db, cfg, tag_list, message.message_id)

    @dp.channel_post()
    async def on_channel_post(message: Message):
        await _handle(message, is_edit=False)

    @dp.edited_channel_post()
    async def on_channel_edit(message: Message):
        await _handle(message, is_edit=True)

    # Те же правила, если кинуть ссылку боту в личку.
    @dp.message(F.text | F.caption)
    async def on_private(message: Message):
        if message.text and message.text.startswith("/"):
            return
        await _handle(message, is_edit=False)

    @dp.edited_message(F.text | F.caption)
    async def on_private_edit(message: Message):
        await _handle(message, is_edit=True)


async def _suggest_typos(notifier, db: Database, cfg: Config,
                         tag_list: list[str], reply_to: int) -> None:
    """Ловит опечатку в теге: «програмирование» при живом «программирование».

    Иначе архив тихо обрастает почти-одинаковыми тегами, и поиск по ним
    находит половину нужного.
    """
    known = db.known_tags(min_uses=2)
    for tag in tag_list:
        if tag in known:
            continue
        similar = tagmod.find_similar(
            tag, known, threshold=cfg.tags.similarity_threshold
        )
        if not similar:
            continue
        other, _ = similar[0]
        uses = db.conn.execute(
            "SELECT uses FROM tags WHERE tag = ?", (other,)
        ).fetchone()
        await notifier.send(
            f"Тег #{tag} встречается впервые и похож на #{other} "
            f"({uses['uses'] if uses else 0} роликов).\n"
            f"Если это опечатка — поправь комментарий, я подхвачу.",
            reply_to=reply_to,
        )


def build_dispatcher(cfg: Config, db: Database, notifier: Notifier) -> Dispatcher:
    dp = Dispatcher()

    def allowed(user_id: int | None) -> bool:
        return not cfg.telegram.owner_id or user_id == cfg.telegram.owner_id

    @dp.callback_query(F.data.startswith("pick:"))
    async def on_pick(call: CallbackQuery):
        if not allowed(call.from_user.id if call.from_user else None):
            await call.answer("Не твой архив", show_alert=True)
            return
        _, task_id, profile = call.data.split(":", 2)
        db.set_task_profile(int(task_id), profile)
        await call.answer(f"Качество: {profile}")
        if call.message:
            await notifier.edit(
                call.message.message_id,
                f"⏳ Ждёт домашний ПК · {profile}",
            )

    @dp.callback_query(F.data.startswith("skip:"))
    async def on_skip(call: CallbackQuery):
        if not allowed(call.from_user.id if call.from_user else None):
            await call.answer("Не твой архив", show_alert=True)
            return
        _, task_id = call.data.split(":", 1)
        db.mark(int(task_id), "skipped")
        await call.answer("Пропущено")
        if call.message:
            await notifier.edit(call.message.message_id, "✖ Пропущено")

    @dp.message(Command("status"))
    async def on_status(message: Message):
        if not allowed(message.from_user.id if message.from_user else None):
            return
        queue = db.pending_count()
        row = db.agent_status()
        if not row or not row["seen_at"]:
            await message.answer(
                f"В очереди: {queue}\n\n"
                f"Домашний ПК ещё ни разу не выходил на связь."
            )
            return

        ago = time.time() - row["seen_at"]
        when = (
            "только что" if ago < 120 else
            f"{int(ago // 60)} мин назад" if ago < 3600 else
            f"{int(ago // 3600)} ч назад" if ago < 86400 else
            datetime.fromtimestamp(row["seen_at"]).strftime("%d.%m %H:%M")
        )
        limit = row["buffer_limit"] or 1
        pct = row["buffer_used"] / limit * 100
        bar = "█" * int(pct / 10) + "░" * (10 - int(pct / 10))
        disk = "подключён" if row["archive_connected"] else "не подключён"

        await message.answer(
            f"В очереди: {queue}\n"
            f"ПК выходил на связь: {when}\n\n"
            f"Буфер {bar} {pct:.0f}%\n"
            f"{storage.human_bytes(row['buffer_used'])} из "
            f"{storage.human_bytes(limit)}\n\n"
            f"Ждут переноса: {row['waiting']}\n"
            f"Внешний диск: {disk}\n\n"
            f"Всего в архиве: {row['videos']} роликов, "
            f"{storage.human_bytes(row['total_bytes'])}"
        )

    @dp.message(Command("backup"))
    async def on_backup(message: Message):
        if not allowed(message.from_user.id if message.from_user else None):
            return
        db.push_command("backup")
        row = db.agent_status()
        connected = row and row["archive_connected"]
        note = (
            "Диск был подключён при последней связи."
            if connected
            else "⚠️ При последней связи диск подключён не был — "
                 "если он не воткнут, перенос не пройдёт."
        )
        await message.answer(
            f"Поручение принято. ПК выполнит перенос, как только выйдет "
            f"на связь.\n{note}"
        )

    @dp.message(Command("tags"))
    async def on_tags(message: Message):
        if not allowed(message.from_user.id if message.from_user else None):
            return
        rows = db.tag_stats(limit=40)
        if not rows:
            await message.answer("Тегов пока нет.")
            return
        await message.answer(
            "Твои теги\n\n" + "\n".join(f"#{r['tag']} — {r['uses']}" for r in rows)
        )

    @dp.message(Command("find"))
    async def on_find(message: Message):
        if not allowed(message.from_user.id if message.from_user else None):
            return
        query = (message.text or "").partition(" ")[2].strip()
        if not query:
            await message.answer("Что искать? Например: /find крещение руси")
            return
        try:
            rows = db.search(query)
        except Exception as exc:
            await message.answer(f"Поиск не удался: {exc}")
            return
        if not rows:
            await message.answer(f"По запросу «{query}» ничего не нашлось.")
            return
        await message.answer(
            "\n\n".join(
                f"{r['title']}\n{r['channel']}\n{r['excerpt']}\n"
                f"https://youtu.be/{r['video_id']}"
                for r in rows
            ),
            disable_web_page_preview=True,
        )

    @dp.message(Command("queue"))
    async def on_queue(message: Message):
        if not allowed(message.from_user.id if message.from_user else None):
            return
        n = db.pending_count()
        await message.answer(f"В очереди: {n}" if n else "Очередь пуста.")

    @dp.message(Command("help", "start"))
    async def on_help(message: Message):
        await message.answer(
            "Кидай сюда ссылки на YouTube — сразу придут кнопки выбора "
            "качества с весом каждого варианта. Не нажмёшь — скачается "
            f"в {cfg.download.default_profile}.\n\n"
            "Комментарий и теги пиши в том же сообщении, что и ссылку. "
            "Правь сколько угодно — правка догонит видео и ляжет рядом "
            "с ним в notes.md.\n\n"
            "Домашний ПК может быть выключен: задания дождутся его.\n\n"
            "/status — очередь, буфер, когда ПК был на связи\n"
            "/backup — поручить ПК перенос на внешний диск\n"
            "/queue — сколько ждёт скачивания\n"
            "/tags — список твоих тегов\n"
            "/find <текст> — поиск по транскриптам архива"
        )

    return dp
