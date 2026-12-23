package io.github.anatoliysolomichev.overyoutube.player

import androidx.media3.common.PlaybackException
import java.io.IOException
import org.schabi.newpipe.extractor.exceptions.ContentNotAvailableException

/*
 * Что делать, когда ролик оборвался. Пропала связь — ролик ни при чём: плеер
 * стоит на месте и ждёт её (PlayerController.awaitRetry), к следующему не
 * переходит. Сервер отверг ссылки — берутся свежие, с того же места: ссылки
 * YouTube привязаны к адресу, с которого их взяли, и с другим Wi-Fi или
 * сотовой сетью перестают работать.
 */

/** Плеер оборвался из-за связи: сервер не ответил или соединение порвалось. */
internal fun connectionLost(errorCode: Int): Boolean =
    errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
        errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT

/** Ролик не удалось даже спросить: до YouTube не достучались. Ответ «ролика
 *  нет», «скрыт», «докажи, что не робот» — это уже ответ, ждать нечего. */
internal fun connectionLost(e: Throwable): Boolean =
    e !is ContentNotAvailableException &&
        generateSequence(e) { it.cause }.take(10).any { it is IOException }

/** Сколько ждать перед попыткой, мс (tries — сколько уже сорвалось): сперва
 *  часто, потом реже. Сменится сеть — пробуем сразу, не дожидаясь. */
internal fun retryDelayMs(tries: Int): Long =
    RETRY_SECONDS[tries.coerceIn(0, RETRY_SECONDS.lastIndex)] * 1000L

private val RETRY_SECONDS = intArrayOf(1, 2, 4, 8, 15, 30)

/** Когда ролику брали свежие ссылки: в какой сети, который раз подряд и
 *  который — с тех пор, как он последний раз поиграл. */
internal data class Refresh(val network: Int, val atMs: Long, val times: Int = 1, val silent: Int = 1) {
    /** Со свежими ссылками ролик поиграл. */
    fun played() = copy(silent = 0)
}

/**
 * Брать ли свежие ссылки снова. Да — если с прошлого раза сменилась сеть или
 * прошло время (ссылки живут несколько часов). Иначе — не без конца: каждый раз
 * это запросы к YouTube с домашнего адреса. Не играют и свежие, взятые
 * MAX_SILENT раза, — дело в самом ролике.
 */
internal fun mayRefresh(last: Refresh?, network: Int, nowMs: Long): Boolean =
    last == null || fresh(last, network, nowMs) || (last.times < MAX_IN_A_ROW && last.silent < MAX_SILENT)

/** Взяли свежие ссылки — запомнить это. */
internal fun refreshed(last: Refresh?, network: Int, nowMs: Long): Refresh =
    if (last == null || fresh(last, network, nowMs)) Refresh(network, nowMs)
    else Refresh(network, nowMs, last.times + 1, last.silent + 1)

/** Прошлый раз уже не в счёт: другая сеть или давно. */
private fun fresh(last: Refresh, network: Int, nowMs: Long) =
    last.network != network || nowMs - last.atMs >= LONG_AGO_MS

private const val LONG_AGO_MS = 15 * 60_000L
private const val MAX_IN_A_ROW = 6
private const val MAX_SILENT = 2
