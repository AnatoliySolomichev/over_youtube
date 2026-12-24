package io.github.anatoliysolomichev.overyoutube.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.anatoliysolomichev.overyoutube.data.Api
import io.github.anatoliysolomichev.overyoutube.local.TakeoutImport
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch

/**
 * Перенос данных: подписки из архива Google. Живёт дольше экрана: большой файл
 * читается долго, и уйти, пока он читается, можно.
 */
class TransferViewModel(application: Application) : AndroidViewModel(application) {
    data class State(
        /** Что делается сейчас; null — ничего. */
        val busy: String? = null,
        /** Чем кончилось прошлое. */
        val message: String? = null,
        val failed: Boolean = false,
    )

    private val _state = MutableStateFlow(State())
    val state = _state.asStateFlow()

    private val _done = Channel<Unit>(Channel.CONFLATED)

    /** Подписки перенесены — ленту пора собирать. */
    val done = _done.receiveAsFlow()

    /** Подписки из файла, который дал Google. */
    fun importSubscriptions(uri: Uri) = work("Читаю файл…") {
        val (added, total) = TakeoutImport.run(getApplication(), uri)
        _done.trySend(Unit)
        if (added == total) "Перенесено подписок: $total."
        else "Подписок в файле: $total, новых: $added."
    }

    /** Открыл экран заново — прошлое сообщение ни к чему. */
    fun forget() {
        if (_state.value.busy == null) _state.value = State()
    }

    private fun work(what: String, block: suspend () -> String) {
        if (_state.value.busy != null) return
        _state.value = State(busy = what)
        viewModelScope.launch {
            _state.value = try {
                State(message = block())
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                State(message = if (e is IOException) "Файл не читается: ${e.message}" else Api.describe(e), failed = true)
            }
        }
    }
}
