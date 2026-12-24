package io.github.anatoliysolomichev.overyoutube

import android.content.Context
import io.github.anatoliysolomichev.overyoutube.local.BackupFile
import io.github.anatoliysolomichev.overyoutube.local.PcAgent
import io.github.anatoliysolomichev.overyoutube.someday.Someday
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

    /** Сколько секунд экран ещё горит, когда видео на паузе или его остановил
     *  таймер сна (с 0.9; до этого после таймера экран горел ещё весь
     *  тайм-аут телефона). */
    const val DEFAULT_PAUSE_SCREEN = 60
    val PAUSE_SCREEN_CHOICES = listOf(0, 30, DEFAULT_PAUSE_SCREEN, 120, 300, 600)

    /** Качество, в котором ролик идёт с YouTube, если в плеере не выбрано
     *  другое: высота кадра, «720» — 720p. 720 — как было до 0.9. */
    const val DEFAULT_PLAY_QUALITY = 720
    val PLAY_QUALITIES = listOf(144, 240, 360, 480, 720, 1080)

    /** «Скачать на телефон»: что предложить сначала — последнее выбранное. */
    const val DEFAULT_DOWNLOAD_QUALITY = "360p"

    /** Таймер сна «Своё время…»: что подставить в поле сначала. */
    const val DEFAULT_SLEEP_CUSTOM = 60

    /** Есть ли у сборки свой сервер (overyoutube.server в local.properties). Нет —
     *  сборка для друзей или из чистого репозитория: лента живёт только на
     *  телефоне, и выбирать не из чего. */
    val hasServer: Boolean = BuildConfig.SERVER_URL.isNotEmpty()

    /** Есть ли куда архивировать: серверу или, без него, своему ПК. Некуда —
     *  приложение про архив, заметки и теги не заикается. */
    val hasArchive: Boolean get() = !serverless.value || PcAgent.configured

    private const val KEY_SCREEN_ON = "screen_on_minutes"
    private const val KEY_PAUSE_SCREEN = "pause_screen_seconds"
    private const val KEY_SERVERLESS = "serverless"
    private const val KEY_PLAY_QUALITY = "play_quality"
    private const val KEY_DOWNLOAD_QUALITY = "download_quality"
    private const val KEY_SLEEP_CUSTOM = "sleep_custom_minutes"

    private val _screenOn = MutableStateFlow(DEFAULT_SCREEN_ON)
    private val _pauseScreen = MutableStateFlow(DEFAULT_PAUSE_SCREEN)
    private val _serverless = MutableStateFlow(!hasServer)
    private val _playQuality = MutableStateFlow(DEFAULT_PLAY_QUALITY)
    private val _downloadQuality = MutableStateFlow(DEFAULT_DOWNLOAD_QUALITY)
    private val _sleepCustom = MutableStateFlow(DEFAULT_SLEEP_CUSTOM)

    /** Лента живёт на телефоне, без сервера (с 0.8): подписки, отметки,
     *  заметки — здесь, RSS проверяет сам телефон, архив уходит на ПК по Wi-Fi.
     *  false — через сервер; у сборки без сервера (hasServer) — всегда true. */
    val serverless: StateFlow<Boolean> = _serverless.asStateFlow()

    /** Сколько минут без касаний экран не гаснет, пока идёт видео. Потом
     *  гаснет, звук играет дальше. */
    val screenOn: StateFlow<Int> = _screenOn.asStateFlow()

    /** Сколько секунд экран не гаснет на паузе и после таймера сна; потом
     *  гаснет, что бы ни было выбрано для «пока идёт видео». */
    val pauseScreen: StateFlow<Int> = _pauseScreen.asStateFlow()

    /** Качество с YouTube по умолчанию — высота кадра (720 = 720p). */
    val playQuality: StateFlow<Int> = _playQuality.asStateFlow()

    /** Качество «Скачать на телефон», выбранное в прошлый раз: 360p, 144p, audio… */
    val downloadQuality: StateFlow<String> = _downloadQuality.asStateFlow()

    /** Последнее «Своё время…» таймера сна, минут. */
    val sleepCustom: StateFlow<Int> = _sleepCustom.asStateFlow()

    private var loaded = false

    /** Читает настройки один раз на процесс; звать можно откуда угодно. */
    fun load(context: Context) {
        if (loaded) return
        loaded = true
        val prefs = prefs(context)
        _screenOn.value = prefs.getInt(KEY_SCREEN_ON, DEFAULT_SCREEN_ON)
        _pauseScreen.value = prefs.getInt(KEY_PAUSE_SCREEN, DEFAULT_PAUSE_SCREEN)
        _serverless.value = !hasServer || prefs.getBoolean(KEY_SERVERLESS, false)
        _playQuality.value = prefs.getInt(KEY_PLAY_QUALITY, DEFAULT_PLAY_QUALITY)
        _downloadQuality.value = prefs.getString(KEY_DOWNLOAD_QUALITY, null) ?: DEFAULT_DOWNLOAD_QUALITY
        _sleepCustom.value = prefs.getInt(KEY_SLEEP_CUSTOM, DEFAULT_SLEEP_CUSTOM)
    }

    fun setServerless(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean(KEY_SERVERLESS, on).apply()
        _serverless.value = on || !hasServer
    }

    fun setScreenOn(context: Context, minutes: Int) {
        prefs(context).edit().putInt(KEY_SCREEN_ON, minutes).apply()
        _screenOn.value = minutes
    }

    fun setPauseScreen(context: Context, seconds: Int) {
        prefs(context).edit().putInt(KEY_PAUSE_SCREEN, seconds).apply()
        _pauseScreen.value = seconds
    }

    fun setPlayQuality(context: Context, height: Int) {
        prefs(context).edit().putInt(KEY_PLAY_QUALITY, height).apply()
        _playQuality.value = height
    }

    fun setDownloadQuality(context: Context, quality: String) {
        prefs(context).edit().putString(KEY_DOWNLOAD_QUALITY, quality).apply()
        _downloadQuality.value = quality
    }

    fun setSleepCustom(context: Context, minutes: Int) {
        prefs(context).edit().putInt(KEY_SLEEP_CUSTOM, minutes).apply()
        _sleepCustom.value = minutes
    }

    /** Настройки для копии данных. Где живёт лента, в неё не идёт: восстановленная живёт
     *  на телефоне. */
    fun toCopy() = BackupFile.Settings(
        screenOn = screenOn.value,
        pauseScreen = pauseScreen.value,
        playQuality = playQuality.value,
        downloadQuality = downloadQuality.value,
        sleepCustom = sleepCustom.value,
    )

    /** Настройки из копии; значения, которых в этой версии нет, — мимо. */
    fun fromCopy(context: Context, copy: BackupFile.Settings) {
        copy.screenOn?.takeIf { it in SCREEN_ON_CHOICES }?.let { setScreenOn(context, it) }
        copy.pauseScreen?.takeIf { it in PAUSE_SCREEN_CHOICES }?.let { setPauseScreen(context, it) }
        copy.playQuality?.takeIf { it in PLAY_QUALITIES }?.let { setPlayQuality(context, it) }
        copy.downloadQuality?.takeIf { it in Someday.QUALITIES }?.let { setDownloadQuality(context, it) }
        copy.sleepCustom?.takeIf { it > 0 }?.let { setSleepCustom(context, it) }
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences("settings", Context.MODE_PRIVATE)
}
