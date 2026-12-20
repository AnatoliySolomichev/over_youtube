package io.github.anatoliysolomichev.overyoutube.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.anatoliysolomichev.overyoutube.data.Api
import io.github.anatoliysolomichev.overyoutube.data.ArchiveBody
import io.github.anatoliysolomichev.overyoutube.data.CacheResponse
import io.github.anatoliysolomichev.overyoutube.data.FeedItem
import io.github.anatoliysolomichev.overyoutube.data.Meta
import io.github.anatoliysolomichev.overyoutube.data.MarkOlderBody
import io.github.anatoliysolomichev.overyoutube.data.MoveBody
import io.github.anatoliysolomichev.overyoutube.data.StateBody
import io.github.anatoliysolomichev.overyoutube.player.PcLink
import io.github.anatoliysolomichev.overyoutube.player.PlayerController
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

class FeedViewModel : ViewModel() {

    data class UiState(
        /** Лента сверху вниз, как отдаёт сервер: первым — самый свежий. */
        val items: List<FeedItem> = emptyList(),
        /** Первая загрузка ещё не пришла. */
        val loading: Boolean = true,
        /** Потянули ленту вниз — сервер обходит каналы. */
        val refreshing: Boolean = false,
        val error: String? = null,
        /** Ролики, появившиеся с прошлой загрузки, — для плашки «↑ N новых». */
        val fresh: Set<String> = emptySet(),
        /** Что лежит на домашнем ПК; null — ещё не загружено. */
        val pc: CacheResponse? = null,
        /** Недавно просмотренное; null — ещё не загружено. */
        val history: List<FeedItem>? = null,
        /** Профили качества для «В архив». */
        val meta: Meta = Meta(listOf("360p", "480p", "720p", "audio", "text")),
    )

    sealed interface Event {
        /** Отметили ролик — можно отменить. previous — состояние до отметки. */
        data class Marked(val item: FeedItem, val state: String) : Event
        data class Message(val text: String) : Event
        /** Ролик вернулся в ленту — показать его, даже если он встал за краем экрана. */
        data class Restored(val videoId: String) : Event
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
    }

    /** Забирает ленту. pulled — потянули вниз: сначала просим сервер обойти каналы. */
    fun load(pulled: Boolean = false) {
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            if (pulled) {
                _state.update { it.copy(refreshing = true) }
                runCatching { Api.feed.refresh() }
            }
            fetch()
            if (pulled) {
                // Обход идёт в фоне; самое свежее обычно приезжает за полминуты.
                delay(20_000)
                fetch()
            }
        }
    }

    private suspend fun fetch() {
        try {
            val response = Api.feed.feed()
            _state.update { old ->
                val known = old.items.mapTo(HashSet()) { it.videoId }
                // С пустой ленты «новым» считать нечего: это первая загрузка или
                // повтор после ошибки, а не ролики, вышедшие только что.
                val fresh = if (old.items.isEmpty()) emptySet() else
                    response.items.map { it.videoId }.filterTo(HashSet()) { it !in known }
                old.copy(
                    items = response.items,
                    loading = false,
                    refreshing = false,
                    error = null,
                    fresh = old.fresh.intersect(response.items.mapTo(HashSet()) { it.videoId }) + fresh,
                )
            }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            _state.update { it.copy(loading = false, refreshing = false, error = Api.describe(e)) }
            return
        }
        loadPc()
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
    }

    /** «В архив»: как ссылка с комментарием в Telegram. Из ленты ролик уходит. */
    fun archive(item: FeedItem, comment: String, profile: String) {
        viewModelScope.launch {
            try {
                val archived = Api.feed.archive(item.videoId, ArchiveBody(comment.trim(), profile))
                _state.update { s ->
                    s.copy(
                        items = s.items.filterNot { it.videoId == item.videoId },
                        history = s.history?.map { if (it.videoId == item.videoId) archived else it },
                    )
                }
                _events.emit(Event.Message("В архив: ${item.title.orEmpty().take(60)}"))
                fetch()
            } catch (e: Exception) {
                _events.emit(Event.Message(Api.describe(e)))
            }
        }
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

    /** Просмотрено или не интересно. Из ленты убираем сразу, не дожидаясь сервера. */
    fun mark(item: FeedItem, state: String) {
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

    /** «Отметить всё старше этого» — всё, что в ленте ниже ролика. */
    fun markOlder(item: FeedItem) {
        viewModelScope.launch {
            try {
                val marked = Api.feed.markOlder(MarkOlderBody(item.videoId)).marked
                fetch()
                _events.emit(Event.Message("Отмечено просмотренными: $marked"))
            } catch (e: Exception) {
                _events.emit(Event.Message(Api.describe(e)))
            }
        }
    }
}
