package io.github.anatoliysolomichev.overyoutube

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Настройки приложения. Живут на телефоне: серверу они ни к чему. */
object AppSettings {
    /** «Не гаснет, пока идёт видео» — без ограничения. */
    const val FOREVER = -1

    /** Сколько минут без касаний экран не гаснет, пока идёт видео (решено
     *  2026-12-21: «минут 5, не больше»). */
    const val DEFAULT_SCREEN_ON = 5

    /** Варианты: 0 — гаснет как обычно, FOREVER — пока идёт видео. */
    val SCREEN_ON_CHOICES = listOf(0, DEFAULT_SCREEN_ON, 15, 30, FOREVER)

    private const val KEY_SCREEN_ON = "screen_on_minutes"
    private const val KEY_SERVERLESS = "serverless"

    private val _screenOn = MutableStateFlow(DEFAULT_SCREEN_ON)
    private val _serverless = MutableStateFlow(false)

    /** Лента живёт на телефоне, без сервера (с 0.8, на пробу): подписки,
     *  отметки, заметки — здесь, RSS проверяет сам телефон, архив уходит на
     *  ПК по Wi-Fi. false — как раньше, через сервер. */
    val serverless: StateFlow<Boolean> = _serverless.asStateFlow()

    /** Сколько минут без касаний экран не гаснет, пока идёт видео. Потом —
     *  как обычно у телефона, звук играет дальше. */
    val screenOn: StateFlow<Int> = _screenOn.asStateFlow()

    private var loaded = false

    fun load(context: Context) {
        if (loaded) return
        loaded = true
        _screenOn.value = prefs(context).getInt(KEY_SCREEN_ON, DEFAULT_SCREEN_ON)
        _serverless.value = prefs(context).getBoolean(KEY_SERVERLESS, false)
    }

    fun setServerless(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean(KEY_SERVERLESS, on).apply()
        _serverless.value = on
    }

    fun setScreenOn(context: Context, minutes: Int) {
        prefs(context).edit().putInt(KEY_SCREEN_ON, minutes).apply()
        _screenOn.value = minutes
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences("settings", Context.MODE_PRIVATE)
}
