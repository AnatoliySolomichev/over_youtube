package io.github.anatoliysolomichev.overyoutube.local

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import io.github.anatoliysolomichev.overyoutube.BuildConfig
import io.github.anatoliysolomichev.overyoutube.data.AddBody
import io.github.anatoliysolomichev.overyoutube.data.ArchiveBody
import io.github.anatoliysolomichev.overyoutube.data.ArchiveOverview
import io.github.anatoliysolomichev.overyoutube.data.ArchiveTask
import io.github.anatoliysolomichev.overyoutube.data.RetryResponse
import io.github.anatoliysolomichev.overyoutube.data.BackupResponse
import io.github.anatoliysolomichev.overyoutube.data.CacheResponse
import io.github.anatoliysolomichev.overyoutube.data.Channel
import io.github.anatoliysolomichev.overyoutube.data.ChannelsResponse
import io.github.anatoliysolomichev.overyoutube.data.DeleteTagResponse
import io.github.anatoliysolomichev.overyoutube.data.FeedApi
import io.github.anatoliysolomichev.overyoutube.data.FeedItem
import io.github.anatoliysolomichev.overyoutube.data.FeedResponse
import io.github.anatoliysolomichev.overyoutube.data.HistoryResponse
import io.github.anatoliysolomichev.overyoutube.data.ListResponse
import io.github.anatoliysolomichev.overyoutube.data.MarkOlderBody
import io.github.anatoliysolomichev.overyoutube.data.MarkedResponse
import io.github.anatoliysolomichev.overyoutube.data.MergeBody
import io.github.anatoliysolomichev.overyoutube.data.MergeResponse
import io.github.anatoliysolomichev.overyoutube.data.Meta
import io.github.anatoliysolomichev.overyoutube.data.MoveBody
import io.github.anatoliysolomichev.overyoutube.data.Note
import io.github.anatoliysolomichev.overyoutube.data.NoteBody
import io.github.anatoliysolomichev.overyoutube.data.Notice
import io.github.anatoliysolomichev.overyoutube.data.PcInfo
import io.github.anatoliysolomichev.overyoutube.data.PositionBody
import io.github.anatoliysolomichev.overyoutube.data.RefreshResponse
import io.github.anatoliysolomichev.overyoutube.data.StateBody
import io.github.anatoliysolomichev.overyoutube.data.SubscribeBody
import io.github.anatoliysolomichev.overyoutube.data.SubscribeResponse
import io.github.anatoliysolomichev.overyoutube.data.TagInfo
import io.github.anatoliysolomichev.overyoutube.data.TagPair
import io.github.anatoliysolomichev.overyoutube.data.TagsAddBody
import io.github.anatoliysolomichev.overyoutube.data.TagsResponse
import kotlin.math.max
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Лента без сервера: то же, что hub (ytarchive/feed.py, db.py, hub.py), только
 * в базе на телефоне. Экраны говорят с ней через тот же FeedApi, что и с
 * сервером, — переключение «сервер / телефон» им незаметно.
 *
 * Архив: «В архив» и правки заметок копятся здесь и уходят на домашний ПК по
 * Wi-Fi (PcAgent), когда телефон дома. Что скачалось — ПК рассказывает сам.
 */
object LocalHub : FeedApi {
    /** Как ошибка сервера с текстом: экраны покажут сообщение как есть. */
    class Failure(message: String) : Exception(message)

    private lateinit var app: Context
    private val helper by lazy { Helper(app) }
    private val db: SQLiteDatabase get() = helper.writableDatabase

    /** Своя область для фоновых дел: обход RSS, связь с ПК. */
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val context: Context get() = app

    fun init(context: Context) {
        app = context.applicationContext
    }

    private val STATES = setOf("new", "started", "watched", "dismissed", "archived", "someday")
    private const val ACTIVE = "('new', 'started')"
    private const val ITEM = "SELECT f.*, t.status AS archive, t.profile AS archive_profile, " +
        "t.error AS archive_error FROM feed f LEFT JOIN tasks t ON t.video_id = f.video_id"
    /** Что видно в ленте: непросмотренное с каналов, на которые подписан, и добавленное
     *  вручную. */
    private const val IN_FEED = "LEFT JOIN channels c ON c.channel_id = f.channel_id " +
        "WHERE f.state IN $ACTIVE AND (f.source != 'rss' OR c.subscribed_at IS NOT NULL)"
    /** Что видно в истории. Вышедшее до подписки (addEntries) в неё не идёт: оно встало
     *  просмотренным в тот же миг, как попало в базу, — человек его не видел. */
    private const val IN_HISTORY = "WHERE f.state IN ('watched', 'dismissed', 'archived') " +
        "AND f.state_at IS NOT NULL AND NOT (f.state = 'watched' AND f.state_at = f.added_at)"
    private const val FAILED_NOTICE_DAYS = 14
    private const val DEFAULT_WARN = 70.0

    fun now(): Double = System.currentTimeMillis() / 1000.0

    // --- база ----------------------------------------------------------------

    private class Helper(context: Context) : SQLiteOpenHelper(context, "local.db", null, 1) {
        override fun onConfigure(db: SQLiteDatabase) {
            db.enableWriteAheadLogging()
        }

        override fun onCreate(db: SQLiteDatabase) {
            for (sql in SCHEMA) db.execSQL(sql)
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
    }

    private val SCHEMA = listOf(
        """CREATE TABLE channels (channel_id TEXT PRIMARY KEY, title TEXT, subscribed_at REAL,
            source TEXT, checked_at REAL, ok_at REAL, error TEXT,
            fail_count INTEGER NOT NULL DEFAULT 0)""",
        """CREATE TABLE feed (video_id TEXT PRIMARY KEY, channel_id TEXT, channel_title TEXT,
            title TEXT, published_at REAL, is_short INTEGER NOT NULL DEFAULT 0,
            source TEXT NOT NULL DEFAULT 'rss', added_at REAL NOT NULL, sort_at REAL NOT NULL,
            state TEXT NOT NULL DEFAULT 'new', position REAL NOT NULL DEFAULT 0, duration INTEGER,
            state_at REAL, duration_tries INTEGER NOT NULL DEFAULT 0, duration_tried_at REAL)""",
        "CREATE INDEX idx_feed_state_sort ON feed(state, sort_at)",
        "CREATE INDEX idx_feed_channel ON feed(channel_id)",
        "CREATE TABLE notes (video_id TEXT PRIMARY KEY, text TEXT, raw TEXT, updated_at REAL, sent_at REAL)",
        """CREATE TABLE tags (tag TEXT PRIMARY KEY, first_seen REAL,
            uses INTEGER NOT NULL DEFAULT 0, hidden INTEGER NOT NULL DEFAULT 0)""",
        "CREATE TABLE video_tags (video_id TEXT NOT NULL, tag TEXT NOT NULL, PRIMARY KEY (video_id, tag))",
        "CREATE INDEX idx_video_tags_tag ON video_tags(tag)",
        "CREATE TABLE tag_aliases (alias TEXT PRIMARY KEY, canonical TEXT NOT NULL)",
        // status: queued — ещё на телефоне, ПК не получил; дальше — как на ПК:
        // pending | running | done | failed | skipped.
        """CREATE TABLE tasks (video_id TEXT PRIMARY KEY, profile TEXT,
            status TEXT NOT NULL DEFAULT 'queued', error TEXT, title TEXT, channel_title TEXT,
            bytes INTEGER, created_at REAL, finished_at REAL)""",
        "CREATE TABLE kv (key TEXT PRIMARY KEY, value TEXT)",
    )

    private fun Cursor.str(column: String): String? =
        getColumnIndex(column).let { if (it < 0 || isNull(it)) null else getString(it) }

    private fun Cursor.dbl(column: String): Double? =
        getColumnIndex(column).let { if (it < 0 || isNull(it)) null else getDouble(it) }

    private fun Cursor.lng(column: String): Long? =
        getColumnIndex(column).let { if (it < 0 || isNull(it)) null else getLong(it) }

    private fun <T> query(sql: String, vararg args: String, map: (Cursor) -> T): List<T> =
        db.rawQuery(sql, args).use { c ->
            val out = ArrayList<T>(c.count)
            while (c.moveToNext()) out += map(c)
            out
        }

    private fun exists(sql: String, vararg args: String): Boolean =
        db.rawQuery(sql, args).use { it.moveToFirst() }

    private fun scalar(sql: String, vararg args: String): Double? =
        db.rawQuery(sql, args).use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getDouble(0) else null }

    /** Запись с параметрами своих типов (числа — числами). Возвращает, сколько строк. */
    private fun write(sql: String, vararg args: Any?): Int {
        db.compileStatement(sql).use { st ->
            args.forEachIndexed { i, arg ->
                val n = i + 1
                when (arg) {
                    null -> st.bindNull(n)
                    is String -> st.bindString(n, arg)
                    is Double -> st.bindDouble(n, arg)
                    is Float -> st.bindDouble(n, arg.toDouble())
                    is Int -> st.bindLong(n, arg.toLong())
                    is Long -> st.bindLong(n, arg)
                    is Boolean -> st.bindLong(n, if (arg) 1 else 0)
                    else -> st.bindString(n, arg.toString())
                }
            }
            val verb = sql.trimStart().substringBefore(' ').uppercase()
            return if (verb == "INSERT") (if (st.executeInsert() >= 0) 1 else 0) else st.executeUpdateDelete()
        }
    }

    private inline fun <T> transaction(block: () -> T): T {
        db.beginTransaction()
        try {
            val result = block()
            db.setTransactionSuccessful()
            return result
        } finally {
            db.endTransaction()
        }
    }

    private suspend fun <T> io(block: () -> T): T = withContext(Dispatchers.IO) { block() }

    fun kv(key: String): String? =
        query("SELECT value FROM kv WHERE key = ?", key) { it.str("value") }.firstOrNull()

    fun setKv(key: String, value: String?) {
        if (value == null) write("DELETE FROM kv WHERE key = ?", key)
        else write("INSERT OR REPLACE INTO kv(key, value) VALUES(?, ?)", key, value)
    }

    private fun item(c: Cursor): FeedItem {
        val id = c.str("video_id").orEmpty()
        return FeedItem(
            videoId = id,
            title = c.str("title"),
            channelId = c.str("channel_id"),
            channelTitle = c.str("channel_title"),
            publishedAt = c.dbl("published_at"),
            addedAt = c.dbl("added_at") ?: 0.0,
            sortAt = c.dbl("sort_at") ?: 0.0,
            state = c.str("state") ?: "new",
            stateAt = c.dbl("state_at"),
            position = c.dbl("position") ?: 0.0,
            duration = c.lng("duration")?.toInt(),
            isShort = (c.lng("is_short") ?: 0L) != 0L,
            source = c.str("source") ?: "rss",
            thumbnail = "https://i.ytimg.com/vi/$id/hqdefault.jpg",
            archive = c.str("archive")?.let { if (it == "queued") "pending" else it },
            archiveProfile = c.str("archive_profile"),
            archiveError = c.str("archive_error"),
        )
    }

    fun get(videoId: String): FeedItem? =
        query("$ITEM WHERE f.video_id = ?", videoId, map = ::item).firstOrNull()

    private fun require(videoId: String): FeedItem =
        get(videoId) ?: throw Failure("Этого ролика нет в ленте")

    // --- лента ---------------------------------------------------------------

    fun items(shorts: Boolean = true): List<FeedItem> = query(
        "$ITEM $IN_FEED " +
            (if (shorts) "" else "AND f.is_short = 0 ") +
            "ORDER BY f.sort_at DESC, f.video_id",
        map = ::item,
    )

    private fun topSortAt(now: Double): Double {
        val top = scalar("SELECT MAX(sort_at) FROM feed WHERE state IN $ACTIVE")
        return if (top == null) now else max(now, top + 1)
    }

    /** С какого времени ролики канала — новые: за неделю до подписки. У каналов,
     *  приехавших с сервера, — не раньше отсечки, мига переезда: всё старше уже
     *  решено там. Подписался потом — отсечка ни при чём, сервер канала не знал. */
    internal fun newSince(subscribedAt: Double?, cutoff: Double): Double {
        val week = (subscribedAt ?: 0.0) - 7 * 86_400
        return if (subscribedAt != null && subscribedAt > cutoff) week else max(cutoff, week)
    }

    /** Ролики из RSS. Известному обновляется только название. Вышедший раньше
     *  срока (newSince) встаёт сразу просмотренным. Возвращает, сколько пришло
     *  новых. */
    fun addEntries(entries: List<Rss.Entry>): Int = transaction {
        val now = now()
        val cutoff = kv("cutoff")?.toDoubleOrNull() ?: 0.0
        val subscribed = HashMap<String, Double?>()
        var fresh = 0
        for (e in entries) {
            if (!Links.isVideoId(e.videoId)) continue
            if (exists("SELECT 1 FROM feed WHERE video_id = ?", e.videoId)) {
                write(
                    "UPDATE feed SET title = COALESCE(NULLIF(?, ''), title), " +
                        "channel_title = COALESCE(NULLIF(?, ''), channel_title), " +
                        "channel_id = COALESCE(NULLIF(channel_id, ''), ?), " +
                        "is_short = MAX(is_short, ?) WHERE video_id = ?",
                    e.title, e.channelTitle, e.channelId, e.isShort, e.videoId,
                )
                continue
            }
            val since = subscribed.getOrPut(e.channelId) {
                scalar("SELECT subscribed_at FROM channels WHERE channel_id = ?", e.channelId)
            }
            val published = if (e.publishedAt > 0) e.publishedAt else now
            val state = if (published >= newSince(since, cutoff)) "new" else "watched"
            write(
                "INSERT INTO feed(video_id, channel_id, channel_title, title, published_at, is_short, " +
                    "source, added_at, sort_at, state, state_at) VALUES(?, ?, ?, ?, ?, ?, 'rss', ?, ?, ?, ?)",
                e.videoId, e.channelId, e.channelTitle, e.title, published, e.isShort, now, published, state, now,
            )
            if (state == "new") fresh++
        }
        fresh
    }

    private fun insertManual(videoId: String, body: AddBody, state: String, sortAt: Double) {
        val now = now()
        write(
            "INSERT INTO feed(video_id, channel_id, channel_title, title, published_at, is_short, " +
                "source, added_at, sort_at, state, duration, state_at) " +
                "VALUES(?, ?, ?, ?, ?, ?, 'manual', ?, ?, ?, ?, ?)",
            videoId, body.channelId.orEmpty(), body.channelTitle.orEmpty(), body.title.orEmpty(),
            now, body.isShort ?: false, now, sortAt, state, body.duration, now,
        )
    }

    /** Ролик вручную («Поделиться», похожие) — в самый верх, то есть после
     *  всего, что сейчас в ленте; уже просмотренный — снова непросмотренный. */
    fun addVideo(videoId: String, body: AddBody): FeedItem {
        if (!Links.isVideoId(videoId)) throw Failure("Это не ссылка на ролик")
        val now = now()
        val top = topSortAt(now)
        if (get(videoId) != null) {
            write(
                "UPDATE feed SET sort_at = ?, source = 'manual', " +
                    "title = COALESCE(NULLIF(title, ''), ?), channel_title = COALESCE(NULLIF(channel_title, ''), ?), " +
                    "state_at = CASE WHEN state IN $ACTIVE THEN state_at ELSE ? END, " +
                    "state = CASE WHEN state IN $ACTIVE THEN state ELSE 'new' END WHERE video_id = ?",
                top, body.title.orEmpty(), body.channelTitle.orEmpty(), now, videoId,
            )
        } else {
            insertManual(videoId, body, "new", top)
        }
        return require(videoId)
    }

    fun setStateNow(videoId: String, state: String): FeedItem {
        if (state !in STATES) throw Failure("Неизвестное состояние $state")
        write(
            "UPDATE feed SET state = ?, state_at = ? WHERE video_id = ? " +
                "AND NOT (state = 'archived' AND ? IN ('watched', 'dismissed', 'started'))",
            state, now(), videoId, state,
        )
        return require(videoId)
    }

    fun setPositionNow(videoId: String, position: Double, duration: Int?): FeedItem {
        if (position < 0) throw Failure("Позиция не может быть отрицательной")
        val started = position > 0
        write(
            "UPDATE feed SET position = ?, duration = COALESCE(?, duration), " +
                "state_at = CASE WHEN state = 'new' AND ? THEN ? ELSE state_at END, " +
                "state = CASE WHEN state = 'new' AND ? THEN 'started' ELSE state END WHERE video_id = ?",
            position, duration, started, now(), started, videoId,
        )
        return require(videoId)
    }

    fun moveNow(videoId: String, up: Int?, above: String?): FeedItem {
        val visible = items()
        val index = visible.indexOfFirst { it.videoId == videoId }
        if (index < 0) throw Failure("Этого ролика нет в ленте")
        val rest = visible.filterIndexed { i, _ -> i != index }
        val slot = when {
            above != null -> rest.indexOfFirst { it.videoId == above }.takeIf { it >= 0 }
                ?: throw Failure("Ролика, над которым ставить, нет в ленте")
            up != null -> max(index - max(up, 1), 0)
            else -> 0
        }
        val sortAt = if (slot == 0) topSortAt(now()) else (rest[slot - 1].sortAt + rest[slot].sortAt) / 2
        write("UPDATE feed SET sort_at = ? WHERE video_id = ?", sortAt, videoId)
        return require(videoId)
    }

    fun markOlderNow(videoId: String, state: String, inclusive: Boolean): Int {
        if (state != "watched" && state != "dismissed") throw Failure("Отмечать можно как watched или dismissed")
        require(videoId)
        val op = if (inclusive) "<=" else "<"
        return write(
            "UPDATE feed SET state = ?, state_at = ? WHERE state IN $ACTIVE " +
                "AND sort_at $op (SELECT sort_at FROM feed WHERE video_id = ?)",
            state, now(), videoId,
        )
    }

    fun historyNow(limit: Int): List<FeedItem> = query(
        "$ITEM $IN_HISTORY ORDER BY f.state_at DESC, f.video_id LIMIT ${limit.coerceIn(1, 500)}",
        map = ::item,
    )

    fun somedayNow(): List<FeedItem> =
        query("$ITEM WHERE f.state = 'someday' ORDER BY f.state_at DESC, f.video_id", map = ::item)

    fun toSomedayNow(videoId: String, body: AddBody): FeedItem {
        if (!Links.isVideoId(videoId)) throw Failure("Это не ссылка на ролик")
        val now = now()
        if (get(videoId) != null) {
            write(
                "UPDATE feed SET state = 'someday', state_at = ?, title = COALESCE(NULLIF(title, ''), ?), " +
                    "channel_title = COALESCE(NULLIF(channel_title, ''), ?), duration = COALESCE(duration, ?) " +
                    "WHERE video_id = ?",
                now, body.title.orEmpty(), body.channelTitle.orEmpty(), body.duration, videoId,
            )
        } else {
            insertManual(videoId, body, "someday", now)
        }
        return require(videoId)
    }

    /** Ролики без длительности: (id, канал). Shorts не в счёт. Не нашлось на
     *  странице канала — снова через 6, 12, 18 часов, и хватит. */
    fun missingDurations(limit: Int = 200): List<Pair<String, String>> {
        val now = now()
        return query(
            "SELECT video_id, channel_id, duration_tries, duration_tried_at FROM feed " +
                "WHERE duration IS NULL AND is_short = 0 AND state IN ('new', 'started', 'someday') " +
                "AND channel_id IS NOT NULL AND channel_id != '' AND duration_tries < 4 " +
                "ORDER BY sort_at LIMIT $limit",
        ) { c ->
            val tries = c.lng("duration_tries") ?: 0
            val at = c.dbl("duration_tried_at") ?: 0.0
            if (now - at >= tries * 6 * 3600.0) c.str("video_id")!! to c.str("channel_id")!! else null
        }.filterNotNull()
    }

    fun setDurations(found: Map<String, Int>, tried: Collection<String>) = transaction {
        for ((id, seconds) in found) {
            if (seconds > 0) write("UPDATE feed SET duration = ? WHERE video_id = ? AND duration IS NULL", seconds, id)
        }
        val now = now()
        for (id in tried) {
            if (id !in found) {
                write("UPDATE feed SET duration_tries = duration_tries + 1, duration_tried_at = ? WHERE video_id = ?", now, id)
            }
        }
    }

    // --- подписки ------------------------------------------------------------

    fun channelsNow(): List<Channel> = query(
        "SELECT c.*, (SELECT COUNT(*) FROM feed f WHERE f.channel_id = c.channel_id " +
            "AND f.state IN $ACTIVE) AS unwatched FROM channels c WHERE c.subscribed_at IS NOT NULL " +
            "ORDER BY c.title COLLATE NOCASE, c.channel_id",
    ) { c ->
        Channel(
            channelId = c.str("channel_id").orEmpty(),
            title = c.str("title").orEmpty(),
            subscribedAt = c.dbl("subscribed_at"),
            source = c.str("source"),
            checkedAt = c.dbl("checked_at"),
            okAt = c.dbl("ok_at"),
            error = c.str("error"),
            failCount = (c.lng("fail_count") ?: 0).toInt(),
            unwatched = (c.lng("unwatched") ?: 0).toInt(),
        )
    }

    /** Подписка. true — её не было. Ролики канала появятся с ближайшим обходом:
     *  вышедшие за неделю до подписки — новыми, старше — сразу просмотренными. */
    fun subscribeNow(channelId: String, title: String, source: String, at: Double = now()): Boolean {
        if (!Links.isChannelId(channelId)) throw Failure("Не похоже на id канала: $channelId")
        val subscribed = scalar("SELECT subscribed_at FROM channels WHERE channel_id = ?", channelId)
        if (subscribed != null) return false
        write("INSERT OR IGNORE INTO channels(channel_id, title, source) VALUES(?, ?, ?)", channelId, title, source)
        write(
            "UPDATE channels SET subscribed_at = ?, source = ?, title = COALESCE(NULLIF(?, ''), title) " +
                "WHERE channel_id = ?",
            at, source, title, channelId,
        )
        return true
    }

    /** Подписки из выгрузки Google: id канала → название. Возвращает, сколько новых. */
    fun subscribeAll(channels: Map<String, String>, source: String): Int = transaction {
        channels.count { (id, title) -> subscribeNow(id, title, source) }
    }

    /** Подписки есть, а роликов ещё ни одного: лента собирается впервые. */
    suspend fun neverGathered(): Boolean = io {
        exists("SELECT 1 FROM channels WHERE subscribed_at IS NOT NULL") && !exists("SELECT 1 FROM feed")
    }

    fun unsubscribeNow(channelId: String): Boolean =
        write("UPDATE channels SET subscribed_at = NULL WHERE channel_id = ? AND subscribed_at IS NOT NULL", channelId) > 0

    /** everOk — хоть одна проверка удалась. */
    data class Due(
        val channelId: String, val checkedAt: Double?, val failCount: Int, val newest: Double?,
        val everOk: Boolean = true,
    )

    /** Каналы с подпиской и когда их проверяли; первыми — ни разу не проверенные. */
    fun channelsForRefresh(): List<Due> = query(
        "SELECT c.channel_id, c.checked_at, c.ok_at, c.fail_count, (SELECT MAX(f.published_at) FROM feed f " +
            "WHERE f.channel_id = c.channel_id AND f.source = 'rss') AS newest FROM channels c " +
            "WHERE c.subscribed_at IS NOT NULL ORDER BY c.checked_at IS NOT NULL, c.checked_at",
    ) { c ->
        Due(
            c.str("channel_id")!!, c.dbl("checked_at"), (c.lng("fail_count") ?: 0).toInt(), c.dbl("newest"),
            everOk = c.dbl("ok_at") != null,
        )
    }

    /** Канал ответил: его ролики и отметка о проверке — одной записью на диск. При
     *  первом обходе каналов сотни, и каждая запись заметна. */
    fun saveChecked(channelId: String, feed: Rss.ChannelFeed): Int = transaction {
        addEntries(feed.entries).also { recordCheck(channelId, null, feed.title) }
    }

    fun recordCheck(channelId: String, error: String?, title: String) {
        val now = now()
        if (error == null) {
            write(
                "UPDATE channels SET checked_at = ?, ok_at = ?, error = NULL, fail_count = 0, " +
                    "title = COALESCE(NULLIF(?, ''), title) WHERE channel_id = ?",
                now, now, title, channelId,
            )
        } else {
            write(
                "UPDATE channels SET checked_at = ?, error = ?, fail_count = fail_count + 1 WHERE channel_id = ?",
                now, error, channelId,
            )
        }
    }

    // --- заметки и теги ------------------------------------------------------

    fun resolveAlias(tag: String): String =
        query("SELECT canonical FROM tag_aliases WHERE alias = ?", tag) { it.str("canonical") }.firstOrNull() ?: tag

    fun videoTags(videoId: String): List<String> =
        query("SELECT tag FROM video_tags WHERE video_id = ? ORDER BY tag", videoId) { it.str("tag")!! }

    /** Комментарий и теги ролика. sent — правка уже на ПК (переезд с сервера). */
    fun saveNote(videoId: String, text: String, raw: String, tags: List<String>,
                 updatedAt: Double = now(), sent: Boolean = false) = transaction {
        write("INSERT OR IGNORE INTO notes(video_id) VALUES(?)", videoId)
        write(
            "UPDATE notes SET text = ?, raw = ?, updated_at = ?, sent_at = ? WHERE video_id = ?",
            text, raw, updatedAt, if (sent) updatedAt else null, videoId,
        )
        val old = videoTags(videoId).toSet()
        val new = tags.toSet()
        for (tag in new - old) {
            write("INSERT OR IGNORE INTO tags(tag, first_seen, uses, hidden) VALUES(?, ?, 0, 0)", tag, updatedAt)
            // Тег, убранный из подсказок, снова поставили ролику — значит, нужен.
            write("UPDATE tags SET hidden = 0, uses = uses + 1 WHERE tag = ?", tag)
            write("INSERT OR IGNORE INTO video_tags(video_id, tag) VALUES(?, ?)", videoId, tag)
        }
        for (tag in old - new) {
            write("DELETE FROM video_tags WHERE video_id = ? AND tag = ?", videoId, tag)
            write("UPDATE tags SET uses = MAX(uses - 1, 0) WHERE tag = ?", tag)
        }
    }

    private data class RawNote(val text: String, val raw: String, val updatedAt: Double?, val sentAt: Double?)

    private fun rawNote(videoId: String): RawNote? = query(
        "SELECT text, raw, updated_at, sent_at FROM notes WHERE video_id = ?", videoId,
    ) { RawNote(it.str("text").orEmpty(), it.str("raw").orEmpty(), it.dbl("updated_at"), it.dbl("sent_at")) }
        .firstOrNull()

    /** Заметка так, как её правят: текст с #тегами; ссылку из Telegram — долой. */
    fun noteNow(videoId: String): Note {
        val note = rawNote(videoId) ?: return Note()
        val tags = videoTags(videoId)
        val comment = Links.stripVideoLinks(note.raw).ifEmpty {
            listOf(note.text, tags.joinToString(" ") { "#$it" }).filter { it.isNotEmpty() }.joinToString("\n")
        }
        return Note(comment = comment, tags = tags, updatedAt = note.updatedAt)
    }

    /** Комментарий с #тегами — в заметку, как это делает сервер. Пустой заводит
     *  заметку, только если она уже была: стёр всё — заметка теперь пустая. */
    fun saveComment(videoId: String, comment: String): Note {
        val c = comment.trim()
        val text = Tags.stripTags(c, keepLines = true)
        val tags = Tags.extract(c).map(::resolveAlias).distinct()
        if (text.isNotEmpty() || tags.isNotEmpty() || rawNote(videoId) != null) saveNote(videoId, text, c, tags)
        return noteNow(videoId)
    }

    fun registry(): TagsResponse {
        val tags = query("SELECT tag, uses FROM tags WHERE hidden = 0 ORDER BY uses DESC, tag") {
            TagInfo(it.str("tag")!!, (it.lng("uses") ?: 0).toInt())
        }
        val similar = Tags.similarPairs(tags.map { it.tag }).map { (a, b) -> TagPair(a, b) }
        return TagsResponse(tags, similar)
    }

    fun addTagsNow(names: List<String>) = transaction {
        val now = now()
        for (tag in names.filter { it.isNotEmpty() }) {
            write("INSERT OR IGNORE INTO tags(tag, first_seen, uses, hidden) VALUES(?, ?, 0, 0)", tag, now)
            write("UPDATE tags SET hidden = 0 WHERE tag = ?", tag)
        }
    }

    /** Слить тег old в new (или переименовать): у роликов, в реестре и в тексте
     *  заметок; дальше old сам становится new. Это правка — уедет на ПК. */
    fun mergeTagNow(old: String, new: String): Int = transaction {
        if (old.isEmpty() || new.isEmpty() || old == new) throw Failure("Нужны два разных тега")
        val firstSeen = scalar("SELECT first_seen FROM tags WHERE tag = ?", old)
            ?: if (exists("SELECT 1 FROM tags WHERE tag = ?", old)) now() else throw Failure("Нет тега #$old")
        write("INSERT OR IGNORE INTO tags(tag, first_seen, uses, hidden) VALUES(?, ?, 0, 0)", new, firstSeen)
        write("UPDATE tags SET hidden = 0, first_seen = MIN(COALESCE(first_seen, ?), ?) WHERE tag = ?", firstSeen, firstSeen, new)
        val videos = query("SELECT video_id FROM video_tags WHERE tag = ?", old) { it.str("video_id")!! }
        for (v in videos) write("INSERT OR IGNORE INTO video_tags(video_id, tag) VALUES(?, ?)", v, new)
        write("DELETE FROM video_tags WHERE tag = ?", old)
        write("UPDATE tags SET uses = (SELECT COUNT(*) FROM video_tags WHERE tag = ?) WHERE tag = ?", new, new)
        write("DELETE FROM tags WHERE tag = ?", old)
        write("UPDATE tag_aliases SET canonical = ? WHERE canonical = ?", new, old)
        write("DELETE FROM tag_aliases WHERE alias = ?", new)
        write("INSERT OR REPLACE INTO tag_aliases(alias, canonical) VALUES(?, ?)", old, new)
        val now = now()
        for (v in videos) {
            val note = rawNote(v) ?: continue
            write(
                "UPDATE notes SET raw = ?, updated_at = ?, sent_at = NULL WHERE video_id = ?",
                Tags.replaceTag(note.raw, old, new), now, v,
            )
        }
        videos.size
    }

    /** Убрать тег из подсказок; ролики, где он стоит, не трогаем. */
    fun deleteTagNow(tag: String): Int {
        if (!exists("SELECT 1 FROM tags WHERE tag = ?", tag)) throw Failure("Нет тега #$tag")
        val used = (scalar("SELECT COUNT(*) FROM video_tags WHERE tag = ?", tag) ?: 0.0).toInt()
        if (used > 0) {
            write("UPDATE tags SET hidden = 1 WHERE tag = ?", tag)
        } else {
            write("DELETE FROM tags WHERE tag = ?", tag)
            write("DELETE FROM tag_aliases WHERE canonical = ?", tag)
        }
        return used
    }

    // --- архив ---------------------------------------------------------------

    private data class Task(val videoId: String, val status: String, val profile: String?)

    private fun task(videoId: String): Task? = query(
        "SELECT video_id, status, profile FROM tasks WHERE video_id = ?", videoId,
    ) { Task(it.str("video_id")!!, it.str("status")!!, it.str("profile")) }.firstOrNull()

    /** «В архив»: заметка и задание — на ПК оно уедет, когда телефон будет дома.
     *  Ролик остаётся, где был. Повторное «В архив» задание не задваивает. */
    fun archiveNow(videoId: String, body: ArchiveBody): FeedItem {
        if (!Links.isVideoId(videoId)) throw Failure("Это не ссылка на ролик")
        if (get(videoId) == null) {
            if (body.title.isNullOrBlank()) throw Failure("Этого ролика нет в ленте")
            insertManual(videoId, AddBody(title = body.title, channelTitle = body.channelTitle, duration = body.duration), "archived", now())
        }
        saveComment(videoId, body.comment)
        val profile = body.profile ?: metaNow().defaultProfile
        val item = require(videoId)
        val existing = task(videoId)
        when {
            existing == null || existing.status == "failed" || existing.status == "skipped" -> {
                write("INSERT OR IGNORE INTO tasks(video_id) VALUES(?)", videoId)
                write(
                    "UPDATE tasks SET status = 'queued', profile = ?, error = NULL, created_at = ?, " +
                        "finished_at = NULL, title = ?, channel_title = ? WHERE video_id = ?",
                    profile, now(), item.title.orEmpty(), item.channelTitle.orEmpty(), videoId,
                )
            }
            // Ждёт ПК — новое качество уедет туда же.
            existing.status == "queued" || existing.status == "pending" ->
                write("UPDATE tasks SET status = 'queued', profile = ? WHERE video_id = ?", profile, videoId)
            else -> Unit
        }
        PcAgent.syncSoon()
        return require(videoId)
    }

    /** «Повторить» на экране «Архив»: не скачавшееся — снова к отправке на ПК.
     *  Заметка не трогается: ПК получит ту же, с прежним временем правки. */
    fun retryNow(videoId: String): RetryResponse {
        val existing = task(videoId)
        if (existing == null || (existing.status != "failed" && existing.status != "skipped")) {
            return RetryResponse(retried = false)
        }
        write("UPDATE tasks SET status = 'queued', error = NULL, finished_at = NULL WHERE video_id = ?", videoId)
        PcAgent.syncSoon()
        return RetryResponse(retried = true)
    }

    private fun archiveTasks(): List<ArchiveTask> = query(
        "SELECT t.rowid AS id, t.*, f.title AS feed_title, f.channel_title AS feed_channel, " +
            "f.duration AS duration, n.text AS comment FROM tasks t " +
            "LEFT JOIN feed f ON f.video_id = t.video_id LEFT JOIN notes n ON n.video_id = t.video_id " +
            "ORDER BY t.created_at DESC",
    ) { c ->
        val id = c.str("video_id")!!
        ArchiveTask(
            id = c.lng("id") ?: 0,
            videoId = id,
            url = Links.canonical(id),
            title = c.str("feed_title")?.ifEmpty { null } ?: c.str("title").orEmpty(),
            channelTitle = c.str("feed_channel")?.ifEmpty { null } ?: c.str("channel_title").orEmpty(),
            duration = c.lng("duration")?.toInt(),
            profile = c.str("profile"),
            status = c.str("status").let { if (it == "queued") "pending" else it ?: "pending" },
            error = c.str("error"),
            createdAt = c.dbl("created_at"),
            finishedAt = c.dbl("finished_at"),
            bytes = c.lng("bytes"),
            comment = c.str("comment").orEmpty(),
            tags = emptyList(),
        )
    }.map { it.copy(tags = videoTags(it.videoId!!)) }

    /** Ссылка — есть ли ролик в архиве; иначе все слова — в названии, канале,
     *  заметке или тегах. Похожее на id ищется ещё и как id. */
    internal fun search(tasks: List<ArchiveTask>, query: String): List<ArchiveTask> {
        val videoId = Links.findVideoId(query)
        val byId = tasks.filter { videoId != null && it.videoId == videoId }
        if ("://" in query || "youtu" in query.lowercase()) return byId
        val words = query.lowercase().split(Regex("""\s+""")).filter { it.isNotEmpty() }
        val byText = tasks.filter { t ->
            val text = "${t.title} ${t.channelTitle} ${t.comment} ${t.tags.joinToString(" ") { "#$it" }}".lowercase()
            words.all { it in text }
        }
        return byId + byText.filter { it !in byId }
    }

    private fun pcInfo(): PcInfo {
        val stored = kv("pc_status")?.let { runCatching { PcAgent.json.decodeFromString(PcInfo.serializer(), it) }.getOrNull() }
            ?: PcInfo()
        return stored.copy(
            online = PcAgent.online,
            seenAt = kv("pc_seen_at")?.toDoubleOrNull(),
            lan = listOfNotNull(PcAgent.base),
            lanToken = BuildConfig.PC_KEY.ifEmpty { null },
            backupPending = kv("backup_requested") != null || stored.backupPending,
        )
    }

    private fun notices(tasks: List<ArchiveTask>, pc: PcInfo, warn: Double): List<Notice> {
        val now = now()
        val out = mutableListOf<Notice>()
        for (t in tasks) {
            val finished = t.finishedAt ?: continue
            if (t.status != "failed" || finished < now - FAILED_NOTICE_DAYS * 86_400) continue
            out += Notice(
                id = "failed-${t.videoId}-${finished.toLong()}", at = finished, kind = "failed",
                text = "Не скачалось «${t.title.ifEmpty { t.url }}»" + (t.error?.let { ": $it" } ?: ""),
                videoId = t.videoId,
            )
        }
        if (pc.bufferLimit > 0) {
            val pct = pc.bufferUsed * 100.0 / pc.bufferLimit
            if (pct >= warn) {
                val at = kv("buffer_warned_at")?.toDoubleOrNull() ?: now.also { setKv("buffer_warned_at", it.toString()) }
                val hint = if (pc.archiveConnected) "диск подключён — нажми «Перенести на диск»"
                else "подключи внешний диск и нажми «Перенести на диск»"
                out += Notice("buffer", at, "buffer", "Архив на ПК занят на ${pct.toInt()}%: $hint")
            } else {
                setKv("buffer_warned_at", null)
            }
        }
        return out.sortedByDescending { it.at }
    }

    fun overviewNow(limit: Int, query: String?): ArchiveOverview {
        val q = query?.trim().orEmpty()
        val all = archiveTasks()
        val shown = (if (q.isEmpty()) all else search(all, q)).take(limit)
        val pc = pcInfo()
        val warn = kv("warn_at_percent")?.toDoubleOrNull() ?: DEFAULT_WARN
        return ArchiveOverview(
            query = q.ifEmpty { null },
            tasks = shown,
            pending = all.count { it.status == "pending" },
            pc = pc,
            notices = notices(all, pc, warn),
            warnAtPercent = warn,
        )
    }

    // --- обмен с ПК (PcAgent) ------------------------------------------------

    /** Задания, которых ПК ещё не получил, — с заметкой. */
    fun queuedTasks(): List<PcAgent.TaskOut> = query(
        "SELECT t.video_id, t.profile, t.title, t.channel_title, n.text, n.raw, n.updated_at " +
            "FROM tasks t LEFT JOIN notes n ON n.video_id = t.video_id WHERE t.status = 'queued'",
    ) { c ->
        val id = c.str("video_id")!!
        PcAgent.TaskOut(
            videoId = id, profile = c.str("profile"), comment = c.str("text").orEmpty(),
            raw = c.str("raw").orEmpty(), tags = emptyList(), noteUpdatedAt = c.dbl("updated_at"),
            title = c.str("title").orEmpty(), channelTitle = c.str("channel_title").orEmpty(),
        )
    }.map { it.copy(tags = videoTags(it.videoId)) }

    fun markTasksSent(tasks: List<PcAgent.TaskOut>) = transaction {
        for (t in tasks) {
            write("UPDATE tasks SET status = 'pending' WHERE video_id = ? AND status = 'queued'", t.videoId)
            if (t.noteUpdatedAt != null) {
                write("UPDATE notes SET sent_at = updated_at WHERE video_id = ? AND updated_at = ?", t.videoId, t.noteUpdatedAt)
            }
        }
    }

    /** Правки заметок к роликам, которые ПК уже знает. */
    fun notesToSend(): List<PcAgent.NoteOut> = query(
        "SELECT n.video_id, n.text, n.raw, n.updated_at FROM notes n JOIN tasks t ON t.video_id = n.video_id " +
            "WHERE t.status != 'queued' AND n.updated_at IS NOT NULL AND (n.sent_at IS NULL OR n.sent_at != n.updated_at)",
    ) { c ->
        PcAgent.NoteOut(c.str("video_id")!!, c.str("text").orEmpty(), c.str("raw").orEmpty(), emptyList(), c.dbl("updated_at")!!)
    }.map { it.copy(tags = videoTags(it.videoId)) }

    fun markNotesSent(saved: List<PcAgent.Saved>) = transaction {
        for (s in saved) {
            val at = s.updatedAt ?: continue
            write("UPDATE notes SET sent_at = updated_at WHERE video_id = ? AND updated_at = ?", s.videoId, at)
        }
    }

    /** Что ПК рассказал о себе и об архиве: состояния заданий, всё скачанное. */
    fun applyPcStatus(status: PcAgent.Status) = transaction {
        for (t in status.tasks) {
            val local = task(t.videoId) ?: continue
            if (local.status == "queued") continue
            write(
                "UPDATE tasks SET status = ?, error = ?, finished_at = COALESCE(?, finished_at) WHERE video_id = ?",
                t.status, t.error, t.finishedAt, t.videoId,
            )
        }
        for (v in status.videos) {
            if (task(v.videoId) == null) {
                write("INSERT OR IGNORE INTO tasks(video_id) VALUES(?)", v.videoId)
                write(
                    "UPDATE tasks SET status = 'done', profile = ?, title = ?, channel_title = ?, bytes = ?, " +
                        "created_at = ?, finished_at = ? WHERE video_id = ?",
                    v.profile, v.title.orEmpty(), v.channel.orEmpty(), v.bytes, v.downloadedAt, v.downloadedAt, v.videoId,
                )
            } else {
                write(
                    "UPDATE tasks SET status = 'done', error = NULL, bytes = ?, title = COALESCE(NULLIF(title, ''), ?), " +
                        "channel_title = COALESCE(NULLIF(channel_title, ''), ?), " +
                        "finished_at = COALESCE(finished_at, ?) WHERE video_id = ? AND status != 'queued'",
                    v.bytes, v.title.orEmpty(), v.channel.orEmpty(), v.downloadedAt, v.videoId,
                )
            }
        }
        setKv("pc_status", PcAgent.json.encodeToString(PcInfo.serializer(), status.pc.copy(backupPending = status.backupPending)))
        setKv("pc_seen_at", now().toString())
        setKv("warn_at_percent", status.warnAtPercent.toString())
    }

    // --- переезд с сервера и Takeout ------------------------------------------

    fun importItem(item: FeedItem) {
        if (!Links.isVideoId(item.videoId)) return
        write("INSERT OR IGNORE INTO feed(video_id, added_at, sort_at) VALUES(?, ?, ?)", item.videoId, item.addedAt, item.sortAt)
        write(
            "UPDATE feed SET channel_id = ?, channel_title = ?, title = ?, published_at = ?, is_short = ?, " +
                "source = ?, added_at = ?, sort_at = ?, state = ?, position = ?, duration = ?, state_at = ? " +
                "WHERE video_id = ?",
            item.channelId.orEmpty(), item.channelTitle.orEmpty(), item.title.orEmpty(), item.publishedAt,
            item.isShort, if (item.source == "rss") "rss" else "manual", item.addedAt, item.sortAt, item.state,
            item.position, item.duration, item.stateAt, item.videoId,
        )
    }

    fun importAll(
        channels: List<Channel>,
        items: List<FeedItem>,
        tags: List<TagInfo>,
        tasks: List<ArchiveTask>,
        notes: Map<String, Note>,
        meta: Meta,
    ) = transaction {
        for (c in channels) {
            write("INSERT OR IGNORE INTO channels(channel_id) VALUES(?)", c.channelId)
            write(
                "UPDATE channels SET title = ?, subscribed_at = ?, source = ?, checked_at = ?, ok_at = ? WHERE channel_id = ?",
                c.title, c.subscribedAt ?: now(), c.source ?: "takeout", c.checkedAt, c.okAt, c.channelId,
            )
        }
        for (item in items) importItem(item)
        for (t in tags) {
            write("INSERT OR IGNORE INTO tags(tag, first_seen, uses, hidden) VALUES(?, ?, 0, 0)", t.tag, now())
            write("UPDATE tags SET uses = ? WHERE tag = ?", t.uses, t.tag)
        }
        for (t in tasks) {
            val id = t.videoId ?: continue
            write("INSERT OR IGNORE INTO tasks(video_id) VALUES(?)", id)
            write(
                "UPDATE tasks SET status = ?, profile = ?, error = ?, title = ?, channel_title = ?, bytes = ?, " +
                    "created_at = ?, finished_at = ? WHERE video_id = ?",
                t.status, t.profile, t.error, t.title, t.channelTitle, t.bytes, t.createdAt, t.finishedAt, id,
            )
        }
        for ((id, note) in notes) {
            val comment = note.comment
            write("INSERT OR REPLACE INTO notes(video_id, text, raw, updated_at, sent_at) VALUES(?, ?, ?, ?, ?)",
                id, Tags.stripTags(comment, keepLines = true), comment, note.updatedAt, note.updatedAt)
            for (tag in note.tags) write("INSERT OR IGNORE INTO video_tags(video_id, tag) VALUES(?, ?)", id, tag)
        }
        setKv("meta", PcAgent.json.encodeToString(Meta.serializer(), meta))
        // Всё, что вышло до переезда и не лежит в ленте, там уже решено.
        setKv("cutoff", (now() - 15 * 60).toString())
        setKv("imported_at", now().toString())
    }

    fun imported(): Boolean = kv("imported_at") != null

    /** Подписок и заданий, которые ждут отправки на ПК. */
    fun counts(): Pair<Int, Int> =
        count("channels WHERE subscribed_at IS NOT NULL") to count("tasks WHERE status = 'queued'")

    // --- копия данных (Backup) -----------------------------------------------

    /** Таблицы, которые идут в копию. */
    private val COPIED = listOf("channels", "feed", "notes", "tags", "video_tags", "tag_aliases", "tasks", "kv")

    /** Из kv — только это. Остальное там про домашний ПК: его адрес и состояние. В файле,
     *  который кладут в облако или пересылают, им не место, а узнаются они заново. */
    private val COPIED_KV = setOf("cutoff", "imported_at", "meta", "warn_at_percent", Backup.SAVED_AT)

    /** Часть таблицы, которая идёт в копию. */
    private fun copied(table: String): String =
        if (table == "kv") "kv WHERE key IN (${COPIED_KV.joinToString { "'$it'" }})" else table

    private fun count(from: String): Int = (scalar("SELECT COUNT(*) FROM $from") ?: 0.0).toInt()

    /** Сколько чего накоплено. */
    fun totals() = BackupFile.Totals(
        subscriptions = count("channels WHERE subscribed_at IS NOT NULL"),
        feed = count("feed f $IN_FEED"),
        history = count("feed f $IN_HISTORY"),
        downloads = count("feed WHERE state = 'someday'"),
        notes = count("notes WHERE COALESCE(raw, '') != '' OR COALESCE(text, '') != ''"),
    )

    /** Вся база разом, одним снимком: каналы, которые проверяются в это же время, копию
     *  не разорвут. */
    internal fun <T> snapshot(block: (BackupFile.Totals, List<BackupFile.Table>) -> T): T = transaction {
        block(
            totals(),
            COPIED.map { table ->
                BackupFile.Table(table, count(copied(table))) { row ->
                    db.rawQuery("SELECT * FROM ${copied(table)}", null).use { c -> while (c.moveToNext()) row(c.toJson()) }
                }
            },
        )
    }

    /** Меняет всё, что здесь есть, на то, что в копии. Не вышло — всё остаётся, как было. */
    internal fun replaceWith(copy: BackupFile.Copy) = transaction {
        for (table in COPIED) {
            write("DELETE FROM ${copied(table)}")
            val columns = db.rawQuery("SELECT * FROM $table LIMIT 0", null).use { it.columnNames.toSet() }
            copy.rows(table) { row -> if (belongs(table, row)) insert(table, row, columns) }
        }
        // Лента теперь на телефоне: переезд с сервера поверх неё больше не нужен.
        if (kv("imported_at") == null) setKv("imported_at", now().toString())
    }

    /** id из копии идут в адреса и в имена папок — чужому там не место. */
    private fun belongs(table: String, row: JsonObject): Boolean {
        fun text(column: String) = (row[column] as? JsonPrimitive)?.content.orEmpty()
        return when (table) {
            "channels" -> Links.isChannelId(text("channel_id"))
            "feed", "notes", "video_tags", "tasks" -> Links.isVideoId(text("video_id"))
            "kv" -> text("key") in COPIED_KV
            else -> true
        }
    }

    private fun Cursor.toJson() = JsonObject(
        buildMap {
            for (i in 0 until columnCount) when (getType(i)) {
                Cursor.FIELD_TYPE_NULL -> Unit
                Cursor.FIELD_TYPE_INTEGER -> put(getColumnName(i), JsonPrimitive(getLong(i)))
                Cursor.FIELD_TYPE_FLOAT -> put(getColumnName(i), JsonPrimitive(getDouble(i)))
                else -> put(getColumnName(i), JsonPrimitive(getString(i)))
            }
        },
    )

    /** Столбец, которого эта версия не знает, пропускается. */
    private fun insert(table: String, row: JsonObject, columns: Set<String>) {
        val values = ContentValues(row.size)
        for ((column, value) in row) {
            if (column !in columns || value !is JsonPrimitive || value is JsonNull) continue
            val text = value.content
            when {
                value.isString -> values.put(column, text)
                text.all { it.isDigit() || it == '-' } -> values.put(column, text.toLong())
                else -> values.put(column, text.toDouble())
            }
        }
        db.insertWithOnConflict(table, null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    // --- FeedApi: то же, что сервер ------------------------------------------

    override suspend fun feed(shorts: Int): FeedResponse = io {
        val items = items(shorts != 0)
        FeedResponse(items, items.size, refreshing = LocalRefresher.running.value)
    }

    override suspend fun add(body: AddBody): FeedItem = io {
        val id = body.videoId ?: body.url?.let(Links::videoId) ?: throw Failure("Это не ссылка на ролик")
        var fields = body
        if (fields.title.isNullOrBlank()) {
            Oembed.lookup(id)?.let { (title, channel) ->
                fields = fields.copy(title = title, channelTitle = fields.channelTitle ?: channel)
            }
        }
        addVideo(id, fields)
    }

    override suspend fun setState(videoId: String, body: StateBody): FeedItem = io { setStateNow(videoId, body.state) }

    override suspend fun setPosition(videoId: String, body: PositionBody): FeedItem =
        io { setPositionNow(videoId, body.position, body.duration) }

    override suspend fun move(videoId: String, body: MoveBody): FeedItem = io { moveNow(videoId, body.up, body.above) }

    override suspend fun markOlder(body: MarkOlderBody): MarkedResponse =
        io { MarkedResponse(markOlderNow(body.videoId, body.state, body.inclusive)) }

    override suspend fun refresh(all: Int?): RefreshResponse =
        RefreshResponse(started = LocalRefresher.start(all == 1))

    override suspend fun archive(videoId: String, body: ArchiveBody): FeedItem = io { archiveNow(videoId, body) }

    override suspend fun retryArchive(videoId: String): RetryResponse = io { retryNow(videoId) }

    override suspend fun note(videoId: String): Note = io { noteNow(videoId) }

    override suspend fun setNote(videoId: String, body: NoteBody): Note = io {
        if (!Links.isVideoId(videoId)) throw Failure("Не похоже на id ролика")
        saveComment(videoId, body.comment).also { PcAgent.syncSoon() }
    }

    override suspend fun archiveOverview(limit: Int, query: String?): ArchiveOverview =
        io { overviewNow(limit, query) }

    override suspend fun backup(): BackupResponse = io {
        setKv("backup_requested", now().toString())
        PcAgent.syncSoon()
        val pc = pcInfo()
        BackupResponse(queued = true, online = pc.online, archiveConnected = pc.archiveConnected)
    }

    override suspend fun deleteFromPc(videoId: String): FeedItem = throw Failure("На ПК этого ролика нет")

    override suspend fun cache(): CacheResponse = io { CacheResponse(pc = pcInfo()) }

    override suspend fun history(limit: Int): HistoryResponse = io { HistoryResponse(historyNow(limit)) }

    override suspend fun someday(): ListResponse = io { ListResponse(somedayNow()) }

    override suspend fun toSomeday(body: AddBody): FeedItem = io {
        val id = body.videoId ?: body.url?.let(Links::videoId) ?: throw Failure("Это не ссылка на ролик")
        toSomedayNow(id, body)
    }

    override suspend fun tags(): TagsResponse = io { registry() }

    override suspend fun addTags(body: TagsAddBody) = io { addTagsNow(Tags.extract(body.text).map(::resolveAlias)) }

    override suspend fun mergeTags(body: MergeBody): MergeResponse = io {
        MergeResponse(mergeTagNow(Tags.normalize(body.from), Tags.normalize(body.into))).also { PcAgent.syncSoon() }
    }

    override suspend fun deleteTag(tag: String): DeleteTagResponse =
        io { DeleteTagResponse(ok = true, videos = deleteTagNow(Tags.normalize(tag))) }

    private fun metaNow(): Meta =
        kv("meta")?.let { runCatching { PcAgent.json.decodeFromString(Meta.serializer(), it) }.getOrNull() }
            ?: Meta(listOf("360p", "480p", "720p", "audio", "text"), "360p")

    override suspend fun meta(): Meta = io { metaNow() }

    override suspend fun channels(): ChannelsResponse = io { ChannelsResponse(channelsNow()) }

    override suspend fun subscribe(body: SubscribeBody): SubscribeResponse = io {
        val id = body.channelId?.let(Links::channelId) ?: body.url?.let(Links::channelId)
            ?: throw Failure("Нужен id канала (UC…)")
        val added = subscribeNow(id, body.title.orEmpty(), "app")
        if (added) LocalRefresher.startChannel(id)
        SubscribeResponse(channelId = id, added = added)
    }

    override suspend fun unsubscribe(channelId: String): SubscribeResponse = io {
        if (!unsubscribeNow(channelId)) throw Failure("Такой подписки нет")
        SubscribeResponse(channelId = channelId, added = false)
    }
}
