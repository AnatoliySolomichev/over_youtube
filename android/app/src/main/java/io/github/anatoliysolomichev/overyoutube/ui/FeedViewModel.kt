package io.github.anatoliysolomichev.overyoutube.ui

import android.app.Application
import android.content.Context
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.anatoliysolomichev.overyoutube.data.AddBody
import io.github.anatoliysolomichev.overyoutube.data.Api
import io.github.anatoliysolomichev.overyoutube.data.ArchiveBody
import io.github.anatoliysolomichev.overyoutube.AppSettings
import io.github.anatoliysolomichev.overyoutube.data.ArchiveOverview
import io.github.anatoliysolomichev.overyoutube.data.CacheResponse
import io.github.anatoliysolomichev.overyoutube.data.Channel
import io.github.anatoliysolomichev.overyoutube.data.FeedResponse
import io.github.anatoliysolomichev.overyoutube.data.SubscribeBody
import io.github.anatoliysolomichev.overyoutube.local.LocalHub
import io.github.anatoliysolomichev.overyoutube.local.LocalRefresher
import io.github.anatoliysolomichev.overyoutube.local.PcAgent
import io.github.anatoliysolomichev.overyoutube.data.FeedItem
import io.github.anatoliysolomichev.overyoutube.data.MergeBody
import io.github.anatoliysolomichev.overyoutube.data.Meta
import io.github.anatoliysolomichev.overyoutube.data.TagInfo
import io.github.anatoliysolomichev.overyoutube.data.TagPair
import io.github.anatoliysolomichev.overyoutube.data.MarkOlderBody
import io.github.anatoliysolomichev.overyoutube.data.MoveBody
import io.github.anatoliysolomichev.overyoutube.data.NoteBody
import io.github.anatoliysolomichev.overyoutube.data.Notice
import io.github.anatoliysolomichev.overyoutube.data.StateBody
import io.github.anatoliysolomichev.overyoutube.player.PcLink
import io.github.anatoliysolomichev.overyoutube.player.PlayerController
import io.github.anatoliysolomichev.overyoutube.someday.Someday
import io.github.anatoliysolomichev.overyoutube.subscribeByLink
import io.github.anatoliysolomichev.overyoutube.subscribedText
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

class FeedViewModel(application: Application) : AndroidViewModel(application) {
    private val context get() = getApplication<Application>()

    data class UiState(
        /** Лента сверху вниз, как отдаёт сервер: первым — самый свежий. */
        val items: List<FeedItem> = emptyList(),
        /** Первая загрузка ещё не пришла. */
        val loading: Boolean = true,
        /** Потянули ленту вниз — сервер обходит каналы. */
        val refreshing: Boolean = false,
        /** Лента собирается впервые (подписки только что перенесли): пока каналы
         *  проверяются, видно ход, а не список, который растёт и сдвигается. */
        val gathering: Boolean = false,
        val error: String? = null,
        /** Ролики, появившиеся с прошлой загрузки, — для плашки «↑ N новых». */
        val fresh: Set<String> = emptySet(),
        /** Что лежит на домашнем ПК; null — ещё не загружено. */
        val pc: CacheResponse? = null,
        /** Недавно просмотренное; null — ещё не загружено. */
        val history: List<FeedItem>? = null,
        /** «Загрузки» с сервера; null — ещё не загружено или нет связи. */
        val someday: List<FeedItem>? = null,
        /** Реестр тегов: сперва частые; similar — что, возможно, стоит слить. */
        val tags: List<TagInfo>? = null,
        val similarTags: List<TagPair> = emptyList(),
        /** Профили качества для «В архив». */
        val meta: Meta = Meta(listOf("360p", "480p", "720p", "audio", "text")),
        /** Экран «Архив»: задания, ПК и его диск; null — ещё не загружено. */
        val archive: ArchiveOverview? = null,
        /** Подписки; null — ещё не загружены. */
        val channels: List<Channel>? = null,
        /** Канал по ссылке ищется у YouTube. */
        val subscribing: Boolean = false,
    ) {
        /** На какие каналы подписан — для «Подписаться» / «Отписаться» в меню. */
        val subscribed: Set<String> get() = channels.orEmpty().mapTo(HashSet()) { it.channelId }
    }

    sealed interface Event {
        /** Отметили ролик — можно отменить. previous — состояние до отметки. */
        data class Marked(val item: FeedItem, val state: String) : Event
        data class Message(val text: String) : Event
        /** Ролик вернулся в ленту — показать его, даже если он встал за краем экрана. */
        data class Restored(val videoId: String) : Event
        /** С ПК новости: не скачалось, архиву пора на диск. more — сколько ещё. */
        data class Notify(val notice: Notice, val more: Int) : Event
        /** Отписался — можно вернуть. */
        data class Unsubscribed(val channel: Channel) : Event
    }

    private val _state = MutableStateFlow(UiState())
    val state = _state.asStateFlow()

    private val _events = MutableSharedFlow<Event>(extraBufferCapacity = 8)
    val events = _events.asSharedFlow()

    private var loadJob: Job? = null

    init {
        // Плеер досмотрел и отметил ролик — из ленты он уходит сразу.
        viewModelScope.launch {
            PlayerController.done.collect { id ->
                _state.update { s -> s.copy(items = s.items.filterNot { it.videoId == id }) }
            }
        }
        // Где остановился — сразу и в ленте, и в истории, и в «Загрузках»:
        // красная полоска под роликом растёт, пока он играет в окне.
        viewModelScope.launch {
            PlayerController.positions.collect { w ->
                fun List<FeedItem>.moved() = map {
                    if (it.videoId == w.videoId) it.copy(position = w.position, duration = w.duration ?: it.duration)
                    else it
                }
                _state.update { s ->
                    s.copy(items = s.items.moved(), history = s.history?.moved(), someday = s.someday?.moved())
                }
            }
        }
    }

    /** Забирает ленту. pulled — потянули вниз: сначала просим сервер обойти каналы. */
    fun load(pulled: Boolean = false) {
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            val local = AppSettings.serverless.value
            if (pulled) _state.update { it.copy(refreshing = true) }
            if (local && _state.value.items.isEmpty() && LocalHub.neverGathered()) {
                _state.update { it.copy(gathering = true) }
            }
            // Без сервера каналы проверяет сам телефон: при каждом открытии — те,
            // кому пора; потянул ленту — все сразу.
            if (pulled || local) runCatching { Api.feed.refresh(all = if (pulled) 1 else null) }
            var response = fetch(pulled)
            checkNotices()
            if (local) PcAgent.syncSoon()
            // Обход идёт в фоне: новое подтягиваем, пока он не кончится.
            var waited = 0
            while (response?.refreshing == true && waited < 180) {
                // Первую ленту ждут, глядя на экран, — спрашиваем чаще.
                val pause = if (_state.value.gathering) 1 else 3
                delay(pause * 1_000L)
                waited += pause
                val checked = !LocalRefresher.checking.value
                response = fetch(pulled)
                if (checked) gathered()
            }
            gathered()
            if (pulled) {
                _state.update { it.copy(refreshing = false) }
                if (local) tellTrouble()
            }
        }
    }

    /** Подписки перенесены из файла, и обход уже идёт — собираем ленту. */
    fun gather() {
        _state.update { it.copy(gathering = it.items.isEmpty()) }
        loadChannels()
        load()
    }

    /** Каналы проверены — показываем, что собралось. Всё это — первая лента, а не «новое». */
    private suspend fun gathered() {
        if (!_state.value.gathering) return
        _state.update { it.copy(gathering = false, fresh = emptySet()) }
        tellTrouble()
    }

    /** Новых роликов ждали, а проверка не удалась — говорим; сам телефон проверяет
     *  каналы молча. Пустая лента скажет сама: там для этого весь экран. */
    private suspend fun tellTrouble() {
        if (_state.value.items.isEmpty()) return
        val text = when (LocalRefresher.trouble.value ?: return) {
            LocalRefresher.Trouble.OFFLINE -> "Нет связи с YouTube: каналы не проверены"
            LocalRefresher.Trouble.REFUSED -> "YouTube не отдал ни одного канала, попробуй позже"
        }
        _events.emit(Event.Message(text))
    }

    /** Сообщение внизу ленты. */
    fun tell(text: String) {
        viewModelScope.launch { _events.emit(Event.Message(text)) }
    }

    /** Режим сменился (сервер ↔ телефон) или данные восстановлены из копии: всё заново. */
    fun reset() {
        loadJob?.cancel()
        _state.value = UiState()
        metaLoaded = false
        load()
    }

    /** pulled — ленту потянули: крутилка, пока идёт обход. */
    private suspend fun fetch(pulled: Boolean = false): FeedResponse? {
        val response = try {
            Api.feed.feed()
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            _state.update { it.copy(loading = false, refreshing = false, error = Api.describe(e)) }
            return null
        }
        run {
            _state.update { old ->
                val known = old.items.mapTo(HashSet()) { it.videoId }
                // С пустой ленты «новым» считать нечего: это первая загрузка или
                // повтор после ошибки, а не ролики, вышедшие только что.
                val fresh = if (old.items.isEmpty()) emptySet() else
                    response.items.map { it.videoId }.filterTo(HashSet()) { it !in known }
                old.copy(
                    items = response.items,
                    loading = false,
                    refreshing = pulled && response.refreshing,
                    error = null,
                    fresh = old.fresh.intersect(response.items.mapTo(HashSet()) { it.videoId }) + fresh,
                )
            }
        }
        loadPc()
        return response
    }

    // --- подписки --------------------------------------------------------------

    fun loadChannels() {
        viewModelScope.launch {
            try {
                val channels = Api.feed.channels().channels
                _state.update { it.copy(channels = channels) }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                if (_state.value.channels == null) _events.emit(Event.Message(Api.describe(e)))
            }
        }
    }

    fun subscribe(channelId: String, title: String) {
        viewModelScope.launch {
            try {
                val added = Api.feed.subscribe(SubscribeBody(channelId = channelId, title = title)).added
                _events.emit(Event.Message(subscribedText(title.ifEmpty { channelId }, added)))
                loadChannels()
            } catch (e: Exception) {
                _events.emit(Event.Message(Api.describe(e)))
            }
        }
    }

    /** Подписка по ссылке или @имени — с экрана «Подписки». */
    fun subscribeTo(link: String, onDone: () -> Unit) {
        viewModelScope.launch {
            _state.update { it.copy(subscribing = true) }
            try {
                val message = subscribeByLink(link)
                onDone()
                loadChannels()
                _events.emit(Event.Message(message))
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                _events.emit(Event.Message(Api.describe(e)))
            } finally {
                _state.update { it.copy(subscribing = false) }
            }
        }
    }

    /** Отписка: ролики канала из ленты прячутся, но не пропадают — вернутся
     *  вместе с подпиской. */
    fun unsubscribe(channel: Channel) {
        viewModelScope.launch {
            try {
                Api.feed.unsubscribe(channel.channelId)
                _state.update { s -> s.copy(channels = s.channels?.filterNot { it.channelId == channel.channelId }) }
                _events.emit(Event.Unsubscribed(channel))
                fetch()
            } catch (e: Exception) {
                _events.emit(Event.Message(Api.describe(e)))
            }
        }
    }

    /** Что лежит на ПК — для кнопки «ПК» и её экрана; заодно где ПК дома. */
    suspend fun loadPc() {
        try {
            val pc = Api.feed.cache()
            PcLink.update(pc.pc)
            _state.update { it.copy(pc = pc) }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            // Старый сервер без ленты на ПК — просто не показываем кнопку.
        }
    }

    fun refreshPc() {
        viewModelScope.launch { loadPc() }
    }

    private var metaLoaded = false

    private suspend fun ensureMeta() {
        if (metaLoaded) return
        runCatching { Api.feed.meta() }.getOrNull()?.takeIf { it.profiles.isNotEmpty() }?.let { meta ->
            _state.update { it.copy(meta = meta) }
            metaLoaded = true
        }
    }

    fun prepareArchive() {
        viewModelScope.launch { ensureMeta() }
        if (_state.value.tags == null) loadTags()
    }

    /** Из диалога «В архив» / «Заметка»: profile = null — правка заметки. */
    fun submitNote(item: FeedItem, comment: String, profile: String?) {
        if (profile == null) saveNote(item, comment) else archive(item, comment, profile)
    }

    /** «В архив»: заметка и задание ПК. Ролик остаётся, где был: в ленте его
     *  досматривают, плеер играет дальше. */
    fun archive(item: FeedItem, comment: String, profile: String) {
        viewModelScope.launch {
            try {
                // Название и прочее — на случай ролика не из ленты (из похожих).
                val body = ArchiveBody(comment.trim(), profile, item.title, item.channelTitle, item.duration)
                val archived = Api.feed.archive(item.videoId, body)
                applyArchive(archived)
                _events.emit(Event.Message("В архив: ${item.title.orEmpty().take(60)}"))
                // Новые теги из комментария — в подсказки.
                if (comment.contains('#')) loadTags()
            } catch (e: Exception) {
                _events.emit(Event.Message(Api.describe(e)))
            }
        }
    }

    /** Ролик ушёл в архив — отметка в ленте, истории, «Загрузках» и плеере. */
    private fun applyArchive(archived: FeedItem) {
        val id = archived.videoId
        fun FeedItem.marked() = if (videoId != id) this else copy(
            archive = archived.archive,
            archiveProfile = archived.archiveProfile,
            archiveError = archived.archiveError,
        )
        _state.update { s ->
            s.copy(
                items = s.items.map { it.marked() },
                history = s.history?.map { it.marked() },
                someday = s.someday?.map { it.marked() },
            )
        }
        PlayerController.updateItem(id) { it.marked() }
    }

    /** Заметка ролика в том виде, в каком её правят. Без связи — исключение. */
    suspend fun loadNote(videoId: String): String = Api.feed.note(videoId).comment

    /** Правка заметки: сколько угодно раз, правка догонит ролик и на ПК. */
    fun saveNote(item: FeedItem, comment: String) {
        viewModelScope.launch {
            try {
                Api.feed.setNote(item.videoId, NoteBody(comment.trim()))
                _events.emit(Event.Message("Заметка сохранена: ${item.title.orEmpty().take(50)}"))
                if (comment.contains('#')) loadTags()
                if (_state.value.archive != null) loadArchive()
            } catch (e: Exception) {
                _events.emit(Event.Message(Api.describe(e)))
            }
        }
    }

    // --- архив и ПК ------------------------------------------------------------

    /** Что ищут на экране «Архив»: ссылка на ролик или слова; пусто — последнее. */
    private var archiveQuery = ""
    private var archiveJob: Job? = null

    fun loadArchive(query: String = archiveQuery) {
        archiveQuery = query.trim()
        archiveJob?.cancel()
        archiveJob = viewModelScope.launch {
            try {
                val overview = Api.feed.archiveOverview(query = archiveQuery.ifEmpty { null })
                _state.update { it.copy(archive = overview) }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                _events.emit(Event.Message(Api.describe(e)))
            }
        }
    }

    /** «Повторить» на экране «Архив»: что не скачалось — снова в очередь ПК,
     *  тем же заданием; заметки не трогаются. */
    fun retryArchive(videoIds: List<String>) {
        val ids = videoIds.distinct()
        if (ids.isEmpty()) return
        viewModelScope.launch {
            var retried = 0
            var failure: String? = null
            for (id in ids) {
                try {
                    if (Api.feed.retryArchive(id).retried) retried++
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    // 404 на «Повторить» отвечает только сервер старше 0.9: такого
                    // запроса он ещё не знает.
                    failure = if (e is retrofit2.HttpException && e.code() == 404) {
                        "Сервер ещё не умеет «Повторить» — его надо обновить"
                    } else {
                        Api.describe(e)
                    }
                }
            }
            val local = AppSettings.serverless.value
            _events.emit(Event.Message(when {
                failure != null && retried == 0 -> failure
                retried == 0 -> "Повторять нечего — уже ждёт ПК или скачано"
                else -> (if (retried == 1) "Снова в очереди" else "Снова в очереди: $retried") +
                    (if (local) " — уйдёт на ПК, когда будешь дома" else " — ПК возьмёт в ближайшую минуту, если включён")
            }))
            loadArchive()
        }
    }

    /** «Перенести на диск»: ПК сделает это при ближайшей связи. */
    fun backup() {
        viewModelScope.launch {
            try {
                val answer = Api.feed.backup()
                _events.emit(Event.Message(when {
                    !answer.archiveConnected -> "Поручено ПК. Но внешний диск при последней связи " +
                        "не был подключён — подключи его, иначе перенос не пройдёт"
                    answer.online -> "Перенос начнётся в ближайшую минуту"
                    else -> "ПК не в сети — перенесёт, когда включится"
                }))
                loadArchive()
            } catch (e: Exception) {
                _events.emit(Event.Message(Api.describe(e)))
            }
        }
    }

    private val noticePrefs by lazy { context.getSharedPreferences("notices", Context.MODE_PRIVATE) }

    /** Вести с ПК — то, о чём раньше писал Telegram-бот: новое показываем один раз. */
    private suspend fun checkNotices() {
        val notices = try {
            Api.feed.archiveOverview(limit = 1).notices
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            return
        }
        val seen = noticePrefs.getString("seen_at", null)?.toDoubleOrNull() ?: 0.0
        val fresh = notices.filter { it.at > seen }
        if (fresh.isEmpty()) return
        noticePrefs.edit().putString("seen_at", fresh.maxOf { it.at }.toString()).apply()
        _events.emit(Event.Notify(fresh.first(), more = fresh.size - 1))
    }

    /**
     * «Удалить с ПК»: из списков ролик уходит сразу. Файл агент стирает за
     * секунду, если ПК включён, иначе — когда включится.
     */
    fun deleteFromPc(item: FeedItem) {
        val online = _state.value.pc?.pc?.online != false
        _state.update { s ->
            s.copy(
                pc = s.pc?.deleting(item.videoId),
                items = s.items.map { if (it.videoId == item.videoId) it.copy(cache = "delete") else it },
                history = s.history?.map { if (it.videoId == item.videoId) it.copy(cache = "delete") else it },
            )
        }
        viewModelScope.launch {
            try {
                Api.feed.deleteFromPc(item.videoId)
                val title = item.title.orEmpty().take(60)
                _events.emit(Event.Message(
                    if (online) "Удалено с ПК: $title" else "ПК не в сети — удалится, когда включится: $title"
                ))
            } catch (e: Exception) {
                _events.emit(Event.Message(Api.describe(e)))
            }
            // Агенту нужна секунда; потом списки — как на самом деле.
            delay(1500)
            loadPc()
        }
    }

    /** Ролик стирается: в счётчиках его уже нет. */
    private fun CacheResponse.deleting(videoId: String): CacheResponse {
        val item = items.firstOrNull { it.videoId == videoId && it.cache == "cached" } ?: return this
        val decided = item.state == "watched" || item.state == "dismissed"
        return copy(
            items = items.map { if (it.videoId == videoId) it.copy(cache = "delete") else it },
            count = count - 1,
            bytes = bytes - (item.cacheBytes ?: 0),
            undecided = undecided - if (decided) 1 else 0,
        )
    }

    /** История: недавно просмотренное, отклонённое и отправленное в архив. */
    fun loadHistory() {
        viewModelScope.launch {
            try {
                val items = Api.feed.history().items
                _state.update { it.copy(history = items) }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                _state.update { it.copy(history = it.history ?: emptyList()) }
                _events.emit(Event.Message(Api.describe(e)))
            }
        }
    }

    // --- похожие ----------------------------------------------------------

    /** Ролик из похожих — в ленту наверх, то есть после всего, что в ней есть. */
    fun addToFeed(item: FeedItem) {
        viewModelScope.launch {
            try {
                Api.feed.add(AddBody.of(item))
                _events.emit(Event.Message("В ленте наверху: ${item.title.orEmpty().take(60)}"))
                fetch()
            } catch (e: Exception) {
                _events.emit(Event.Message(Api.describe(e)))
            }
        }
    }

    /** «Смотреть сейчас» ролик из похожих: заводим его в ленте, чтобы после
     *  просмотра он попал в историю и решение по нему не потерялось. */
    fun watchNow(item: FeedItem) {
        viewModelScope.launch { runCatching { Api.feed.add(AddBody.of(item)) } }
    }

    // --- «Загрузки» (на сервере — состояние someday) ---------------------------

    fun loadSomeday() {
        viewModelScope.launch {
            try {
                val items = Api.feed.someday().items
                Someday.cleanup(context, items.mapTo(HashSet()) { it.videoId })
                _state.update { it.copy(someday = items) }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                // Без связи список берётся из того, что уже скачано.
                _state.update { it.copy(someday = null) }
            }
        }
    }

    /** В «Загрузки»: из ленты уходит, на телефон скачивается по Wi-Fi. */
    fun toSomeday(item: FeedItem, quality: String) {
        Someday.add(context, item, quality)
        _state.update { s -> s.copy(items = s.items.filterNot { it.videoId == item.videoId }) }
        viewModelScope.launch {
            try {
                Api.feed.toSomeday(AddBody.of(item))
                _events.emit(Event.Message("В загрузках: ${item.title.orEmpty().take(50)} — скачается по Wi-Fi"))
                fetch()
                loadSomeday()
            } catch (e: Exception) {
                Someday.delete(context, item.videoId)
                _events.emit(Event.Message(Api.describe(e)))
                fetch()
            }
        }
    }

    /** Из «Загрузок» обратно в ленту или «Удалить»: файл с телефона стирается. */
    fun leaveSomeday(item: FeedItem, state: String) {
        _state.update { s -> s.copy(someday = s.someday?.filterNot { it.videoId == item.videoId }) }
        Someday.delete(context, item.videoId)
        viewModelScope.launch {
            try {
                Api.feed.setState(item.videoId, StateBody(state))
                _events.emit(Event.Message(
                    if (state == "new") "Снова в ленте: ${item.title.orEmpty().take(60)}"
                    else "Удалено: ${item.title.orEmpty().take(60)}"
                ))
                fetch()
            } catch (e: Exception) {
                _events.emit(Event.Message(Api.describe(e)))
                loadSomeday()
            }
        }
    }

    // --- теги ----------------------------------------------------------------

    fun loadTags() {
        viewModelScope.launch {
            try {
                val response = Api.feed.tags()
                _state.update { it.copy(tags = response.tags, similarTags = response.similar) }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                if (_state.value.tags == null) _state.update { it.copy(tags = emptyList()) }
            }
        }
    }

    /** Слить тег from в into (into может быть новым именем — переименование). */
    fun mergeTag(from: String, into: String) {
        viewModelScope.launch {
            try {
                val videos = Api.feed.mergeTags(MergeBody(from, into)).videos
                _events.emit(Event.Message(
                    "#$from → #$into" + if (videos > 0) " · у роликов: $videos" else ""
                ))
                loadTags()
            } catch (e: Exception) {
                _events.emit(Event.Message(Api.describe(e)))
            }
        }
    }

    /** Убрать тег из подсказок. Ролики, где он уже стоит, не трогаем: архив
     *  остаётся таким, каким его записали (решено 2026-12-21). */
    fun deleteTag(tag: String) {
        viewModelScope.launch {
            try {
                val kept = Api.feed.deleteTag(tag).videos
                _state.update { s -> s.copy(tags = s.tags?.filterNot { it.tag == tag }) }
                _events.emit(Event.Message(
                    if (kept > 0) "#$tag убран из подсказок — у роликов ($kept) остался" else "Тег #$tag удалён"
                ))
                loadTags()
            } catch (e: Exception) {
                _events.emit(Event.Message(Api.describe(e)))
            }
        }
    }

    /** «Вернуть в ленту»: снова непросмотренный, на прежнем месте — обычно
     *  в самом низу, то есть следующий. */
    fun restore(item: FeedItem) {
        viewModelScope.launch {
            try {
                Api.feed.setState(item.videoId, StateBody("new"))
                _state.update { s -> s.copy(history = s.history?.filterNot { it.videoId == item.videoId }) }
                _events.emit(Event.Message("Снова в ленте: ${item.title.orEmpty().take(60)}"))
                fetch()
            } catch (e: Exception) {
                _events.emit(Event.Message(Api.describe(e)))
            }
        }
    }

    fun seen(videoId: String) {
        if (videoId in _state.value.fresh) _state.update { it.copy(fresh = it.fresh - videoId) }
    }

    fun clearFresh() = _state.update { it.copy(fresh = emptySet()) }

    /** «Удалить» (dismissed) — свайп в любую сторону. Из ленты убираем сразу, не
     *  дожидаясь сервера; ролик уходит в историю, оттуда его можно вернуть. */
    fun mark(item: FeedItem, state: String = "dismissed") {
        _state.update { s -> s.copy(items = s.items.filterNot { it.videoId == item.videoId }) }
        viewModelScope.launch {
            try {
                Api.feed.setState(item.videoId, StateBody(state))
                _events.emit(Event.Marked(item, state))
            } catch (e: Exception) {
                _events.emit(Event.Message(Api.describe(e)))
                fetch()
            }
        }
    }

    /** Отмена отметки: прежнее состояние (новый или начатый) и обратно в ленту. */
    fun undo(item: FeedItem) {
        viewModelScope.launch {
            try {
                Api.feed.setState(item.videoId, StateBody(item.state))
            } catch (e: Exception) {
                _events.emit(Event.Message(Api.describe(e)))
                return@launch
            }
            fetch()
            _events.emit(Event.Restored(item.videoId))
        }
    }

    /** Отложить: up = null — в самый верх, иначе на up роликов вверх. */
    fun move(item: FeedItem, up: Int? = null) {
        viewModelScope.launch {
            try {
                Api.feed.move(item.videoId, MoveBody(up = up))
                fetch()
                _events.emit(Event.Message(if (up == null) "Отложено в самый верх" else "Поднято на $up"))
            } catch (e: Exception) {
                _events.emit(Event.Message(Api.describe(e)))
            }
        }
    }

    /** «Удалить всё ниже» — всё, что в ленте ниже ролика: после перерыва. */
    fun markOlder(item: FeedItem) {
        viewModelScope.launch {
            try {
                val marked = Api.feed.markOlder(MarkOlderBody(item.videoId, state = "dismissed")).marked
                fetch()
                _events.emit(Event.Message("Удалено в историю: $marked"))
            } catch (e: Exception) {
                _events.emit(Event.Message(Api.describe(e)))
            }
        }
    }
}
