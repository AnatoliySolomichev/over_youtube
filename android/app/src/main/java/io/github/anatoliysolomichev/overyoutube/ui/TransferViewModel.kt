package io.github.anatoliysolomichev.overyoutube.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.anatoliysolomichev.overyoutube.AppSettings
import io.github.anatoliysolomichev.overyoutube.data.Api
import io.github.anatoliysolomichev.overyoutube.local.Backup
import io.github.anatoliysolomichev.overyoutube.local.BackupFile
import io.github.anatoliysolomichev.overyoutube.local.LocalHub
import io.github.anatoliysolomichev.overyoutube.local.TakeoutImport
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Перенос данных: подписки из архива Google, копия всего в файл и обратно. Живёт
 * дольше экрана: большой файл читается долго, и уйти, пока он читается, можно.
 */
class TransferViewModel(application: Application) : AndroidViewModel(application) {
    /** Откуда начали: там видно и ход, и чем кончилось. */
    enum class Place { SUBSCRIPTIONS, COPY }

    data class State(
        val place: Place = Place.SUBSCRIPTIONS,
        /** Что делается сейчас; null — ничего. */
        val busy: String? = null,
        /** Чем кончилось прошлое. */
        val message: String? = null,
        val failed: Boolean = false,
        /** Копия проверена и ждёт решения: на телефоне уже что-то есть. */
        val ask: Ask? = null,
    )

    /** Заменить here (что сейчас) на copy? undo — это то, что было до восстановления. */
    data class Ask(val copy: BackupFile.About, val here: BackupFile.Totals, val undo: Boolean)

    /** Что перенесено: от этого зависит, как показывать ленту. */
    enum class Done { SUBSCRIPTIONS, COPY }

    private val _state = MutableStateFlow(State())
    val state = _state.asStateFlow()

    private val _done = Channel<Done>(Channel.CONFLATED)
    val done = _done.receiveAsFlow()

    private val app get() = getApplication<Application>()

    /** Файл, который выбрали: архив Google или своя копия — что это, видно по нему самому. */
    fun open(uri: Uri, place: Place) = work(place, "Читаю файл…") {
        if (Backup.isCopy(app, uri)) offer(Backup.take(app, uri)) else subscriptions(uri, place)
    }

    private suspend fun subscriptions(uri: Uri, place: Place): State {
        val (added, total) = try {
            TakeoutImport.run(app, uri)
        } catch (e: LocalHub.Failure) {
            // Искал копию — советы про страницу Google ни к чему.
            throw if (place == Place.COPY) BackupFile.foreign() else e
        }
        _done.trySend(Done.SUBSCRIPTIONS)
        return State(
            message = if (added == total) "Перенесено подписок: $total." else "Подписок в файле: $total, новых: $added.",
        )
    }

    /** Терять нечего — восстанавливаем сразу, иначе сперва спрашиваем. */
    private suspend fun offer(copy: BackupFile.About): State {
        val here = Backup.here()
        if (here.isEmpty && AppSettings.serverless.value) return restored { Backup.restore(app) }
        return State(ask = Ask(copy, here, undo = false))
    }

    /** «Заменить» в вопросе. */
    fun confirm() {
        val ask = _state.value.ask ?: return
        work(Place.COPY, "Восстанавливаю…") { restored { if (ask.undo) Backup.undo(app) else Backup.restore(app) } }
    }

    private suspend fun restored(replace: suspend () -> BackupFile.Totals): State {
        val totals = replace()
        _done.trySend(Done.COPY)
        val downloads = if (totals.downloads > 0) " «Загрузки» докачаются по Wi-Fi." else ""
        return State(message = "Восстановлено: ${totals.words()}.$downloads")
    }

    fun decline() {
        if (_state.value.ask?.undo == false) Backup.drop(app)
        _state.update { it.copy(ask = null) }
    }

    /** «Вернуть, что было до восстановления»: тоже сперва спрашиваем. */
    fun askUndo() = work(Place.COPY, "Читаю файл…") {
        State(ask = Ask(Backup.beforeRestore(app), Backup.here(), undo = true))
    }

    fun save(uri: Uri) = work(Place.COPY, "Сохраняю копию…") {
        State(message = "Копия сохранена: ${Backup.save(app, uri).words()}.")
    }

    /** Открыл экран заново — прошлое сообщение ни к чему. */
    fun forget() {
        if (_state.value.busy == null && _state.value.ask == null) _state.value = State()
    }

    private fun work(place: Place, what: String, block: suspend () -> State) {
        if (_state.value.busy != null) return
        _state.value = State(place, busy = what)
        viewModelScope.launch {
            _state.value = try {
                block().copy(place = place)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                val why = if (e is IOException) "Файл не читается: ${e.message}" else Api.describe(e)
                State(place, message = why, failed = true)
            }
        }
    }
}

/** «подписок 312, непросмотренных 251, в истории 40» — чего нет, о том молчим. */
internal fun BackupFile.Totals.words(): String = listOfNotNull(
    "подписок $subscriptions".takeIf { subscriptions > 0 },
    "непросмотренных $feed".takeIf { feed > 0 },
    "в истории $history".takeIf { history > 0 },
    "в «Загрузках» $downloads".takeIf { downloads > 0 },
    "заметок $notes".takeIf { notes > 0 },
).joinToString(", ").ifEmpty { "ничего" }
