package io.github.anatoliysolomichev.overyoutube

import android.app.PictureInPictureParams
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Rational
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.anatoliysolomichev.overyoutube.data.FeedItem
import io.github.anatoliysolomichev.overyoutube.local.LocalWorker
import io.github.anatoliysolomichev.overyoutube.ui.ChannelsScreen
import io.github.anatoliysolomichev.overyoutube.player.PlayerController
import io.github.anatoliysolomichev.overyoutube.someday.Someday
import io.github.anatoliysolomichev.overyoutube.ui.ArchiveDialogFor
import io.github.anatoliysolomichev.overyoutube.ui.ArchiveScreen
import io.github.anatoliysolomichev.overyoutube.ui.FeedScreen
import io.github.anatoliysolomichev.overyoutube.ui.FeedViewModel
import io.github.anatoliysolomichev.overyoutube.ui.FloatingPlayer
import io.github.anatoliysolomichev.overyoutube.ui.HistoryScreen
import io.github.anatoliysolomichev.overyoutube.ui.OverYouTubeTheme
import io.github.anatoliysolomichev.overyoutube.ui.PcScreen
import io.github.anatoliysolomichev.overyoutube.ui.PipVideo
import io.github.anatoliysolomichev.overyoutube.ui.PlayerScreen
import io.github.anatoliysolomichev.overyoutube.ui.RestoreDialog
import io.github.anatoliysolomichev.overyoutube.ui.SettingsScreen
import io.github.anatoliysolomichev.overyoutube.ui.SomedayScreen
import io.github.anatoliysolomichev.overyoutube.ui.TagsScreen
import io.github.anatoliysolomichev.overyoutube.ui.TakeoutScreen
import io.github.anatoliysolomichev.overyoutube.ui.TransferViewModel
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    /** Пришли из уведомления плеера — открыть экран плеера. */
    private val openPlayer = mutableStateOf(false)

    /** Окно поверх других приложений (картинка в картинке): видно только видео. */
    private val inPip = mutableStateOf(false)

    /** «Поделиться» → «Найти в архиве»: что искать на экране «Архив». */
    private val findInArchive = mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        AppSettings.load(this)
        openPlayer.value = intent?.getBooleanExtra(EXTRA_OPEN_PLAYER, false) == true
        if (savedInstanceState == null) takeShared(intent)
        // Недокачанное в «Загрузках» докачается, как появится Wi-Fi.
        Someday.schedule(this)
        // Играет видео — свернул приложение, и оно продолжается в окне поверх
        // других; на паузе приложение сворачивается как обычно.
        lifecycleScope.launch {
            PlayerController.state.collect {
                updatePip(it)
                updateScreenOn()
            }
        }
        lifecycleScope.launch { AppSettings.screenOn.collect { updateScreenOn() } }
        lifecycleScope.launch { AppSettings.pauseScreen.collect { updateScreenOn() } }
        // Лента на телефоне — каналы проверяются и в фоне, раз в полчаса.
        lifecycleScope.launch {
            AppSettings.serverless.collect { on ->
                if (on) LocalWorker.schedule(this@MainActivity) else LocalWorker.cancel(this@MainActivity)
            }
        }
        setContent {
            OverYouTubeTheme {
                val vm: FeedViewModel = viewModel()
                val transfer: TransferViewModel = viewModel()
                LaunchedEffect(Unit) {
                    transfer.done.collect { done ->
                        if (done == TransferViewModel.Done.SUBSCRIPTIONS) {
                            vm.gather()
                        } else {
                            vm.reset()
                            vm.tell("Всё вернулось из копии")
                        }
                    }
                }
                val player by PlayerController.state.collectAsStateWithLifecycle()
                // Сменили, где живёт лента (сервер ↔ телефон), — всё заново.
                val serverless by AppSettings.serverless.collectAsStateWithLifecycle()
                var mode by remember { mutableStateOf(serverless) }
                LaunchedEffect(serverless) {
                    if (serverless != mode) {
                        mode = serverless
                        vm.reset()
                    }
                }
                var channelsBack by rememberSaveable { mutableStateOf("feed") }
                var takeoutBack by rememberSaveable { mutableStateOf("settings") }
                var screen by rememberSaveable { mutableStateOf("feed") }
                // Куда вернуться из плеера: в ленту, на «На ПК», в историю, в «Загрузки».
                var playerBack by rememberSaveable { mutableStateOf("feed") }
                var archiveFor by remember { mutableStateOf<FeedItem?>(null) }
                val openPlayerFrom = { from: String -> playerBack = from; screen = "player" }

                LaunchedEffect(openPlayer.value) {
                    if (openPlayer.value) {
                        if (screen != "player") openPlayerFrom(screen)
                        openPlayer.value = false
                    }
                }
                // Поделились ссылкой «Найти в архиве» — сразу экран «Архив» с поиском.
                var archiveQuery by rememberSaveable { mutableStateOf<String?>(null) }
                LaunchedEffect(findInArchive.value) {
                    findInArchive.value?.let {
                        archiveQuery = it
                        screen = "archive"
                        findInArchive.value = null
                    }
                }

                // Держатель состояния: вернувшись с другого экрана, лента стоит
                // там же, где её оставили, — и после окна поверх других тоже.
                val saved = rememberSaveableStateHolder()
                if (inPip.value) {
                    PipVideo(player)
                    return@OverYouTubeTheme
                }
                Box(Modifier.fillMaxSize()) {
                    saved.SaveableStateProvider(screen) {
                        when (screen) {
                            "pc" -> PcScreen(vm, onBack = { screen = "feed" }, onOpenPlayer = { openPlayerFrom("pc") })
                            "history" -> HistoryScreen(
                                vm,
                                onBack = { screen = "feed" },
                                onOpenPlayer = { openPlayerFrom("history") },
                            )
                            "someday" -> SomedayScreen(
                                vm,
                                onBack = { screen = "feed" },
                                onOpenPlayer = { openPlayerFrom("someday") },
                            )
                            "tags" -> TagsScreen(vm, onBack = { screen = "feed" })
                            "archive" -> ArchiveScreen(vm, onBack = { screen = "feed" }, initialQuery = archiveQuery)
                            "settings" -> SettingsScreen(
                                transfer,
                                onBack = { screen = "feed" },
                                onOpenChannels = { channelsBack = "settings"; screen = "channels" },
                                onOpenTakeout = { takeoutBack = "settings"; screen = "takeout" },
                            )
                            "channels" -> ChannelsScreen(
                                vm,
                                onBack = { screen = channelsBack },
                                onOpenTakeout = { takeoutBack = "channels"; screen = "takeout" },
                            )
                            "takeout" -> TakeoutScreen(transfer, onBack = { screen = takeoutBack })
                            "player" -> PlayerScreen(
                                vm,
                                onBack = { screen = playerBack },
                                onArchive = { vm.prepareArchive(); archiveFor = it },
                            )
                            else -> FeedScreen(
                                vm,
                                transfer,
                                onOpenPc = { screen = "pc" },
                                onOpenPlayer = { openPlayerFrom("feed") },
                                onOpenHistory = { screen = "history" },
                                onOpenSomeday = { screen = "someday" },
                                onOpenTags = { screen = "tags" },
                                onOpenArchive = { archiveQuery = null; screen = "archive" },
                                onOpenSettings = { screen = "settings" },
                                onOpenChannels = { channelsBack = "feed"; screen = "channels" },
                            )
                        }
                    }
                    // Ушёл из плеера, а ролик играет, — он в плавающем окне поверх
                    // любого экрана: смотришь и листаешь историю.
                    if (screen != "player") {
                        FloatingPlayer(player, onOpen = { openPlayerFrom(screen) })
                    }
                }

                // «В архив…» из плеера: ролик играет дальше — его досматривают,
                // а заметку можно поправить там же («Заметка…»).
                archiveFor?.let { item -> ArchiveDialogFor(vm, item) { archiveFor = null } }

                // Выбрали копию, а на телефоне уже что-то есть, — на каком бы экране ни были.
                val moving by transfer.state.collectAsStateWithLifecycle()
                moving.ask?.let { RestoreDialog(it, onConfirm = transfer::confirm, onDismiss = transfer::decline) }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra(EXTRA_OPEN_PLAYER, false)) openPlayer.value = true
        takeShared(intent)
    }

    /** Ссылка из «Поделиться» → «Найти в архиве». */
    private fun takeShared(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND) return
        intent.getStringExtra(Intent.EXTRA_TEXT)?.trim()?.takeIf { it.isNotEmpty() }?.let {
            findInArchive.value = it
        }
    }

    // --- экран не гаснет, пока идёт видео ------------------------------------

    private val handler = Handler(Looper.getMainLooper())
    private var lastTouch = SystemClock.elapsedRealtime()
    private val recheckScreen = Runnable { updateScreenOn() }
    private var started = false
    /** Когда видео встало (пауза, таймер сна, конец); 0 — идёт или его нет. */
    private var pausedAt = 0L
    private var wasPlaying = false

    /**
     * Экран держим своим замком, а не флагом окна FLAG_KEEP_SCREEN_ON: флаг,
     * когда его снимают, продлевает экран ещё на весь тайм-аут телефона
     * (замок окна у Android — с ON_AFTER_RELEASE). Из-за этого после таймера
     * сна экран горел долго (2026-12-23). Свой замок отпускается без
     * продления: не касался экрана давно — гаснет сразу.
     */
    @Suppress("DEPRECATION")
    private val screenLock: PowerManager.WakeLock by lazy {
        getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK, "overyoutube:screen")
            .apply { setReferenceCounted(false) }
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        lastTouch = SystemClock.elapsedRealtime()
        updateScreenOn()
    }

    /**
     * Пока идёт видео, экран не гаснет — сколько задано в настройках (5 минут
     * без касаний или пока идёт). Встало видео — на паузе, по таймеру сна, в
     * конце — экран горит ещё «Экран на паузе» (минуту) после остановки или
     * последнего касания и гаснет, что бы ни было выбрано для «пока идёт».
     * Звук без картинки экран не держит.
     */
    private fun updateScreenOn() {
        handler.removeCallbacks(recheckScreen)
        val state = PlayerController.state.value
        val now = SystemClock.elapsedRealtime()
        val showing = state.current != null && state.hasVideo
        val playing = showing && state.isPlaying
        when {
            playing || !showing -> pausedAt = 0L
            wasPlaying -> pausedAt = now
        }
        wasPlaying = playing
        val left = ScreenTimeout.left(
            started = started,
            playing = playing,
            paused = pausedAt > 0,
            sincePlayTouchMs = now - lastTouch,
            sincePauseMs = now - maxOf(pausedAt, lastTouch),
            playMinutes = AppSettings.screenOn.value,
            pauseSeconds = AppSettings.pauseScreen.value,
        )
        if (left > 0) {
            // Замок с запасом на случай, если приложение умрёт: дольше 10 минут
            // подряд он сам не держит — перепроверка его продлит.
            val hold = minOf(left, MAX_SCREEN_HOLD_MS)
            screenLock.acquire(hold + 5_000)
            handler.postDelayed(recheckScreen, hold)
        } else if (screenLock.isHeld) {
            screenLock.release()
        }
    }

    override fun onStart() {
        super.onStart()
        started = true
        updateScreenOn()
        PlayerController.setForeground(true)
    }

    override fun onStop() {
        super.onStop()
        // Экран погас или приложение ушло в фон без окна поверх других —
        // играет один звук, и экран больше не наш.
        started = false
        updateScreenOn()
        PlayerController.setForeground(false)
    }

    override fun onDestroy() {
        handler.removeCallbacks(recheckScreen)
        if (screenLock.isHeld) screenLock.release()
        super.onDestroy()
    }

    // --- окно поверх других приложений -------------------------------------

    private val pipSupported by lazy {
        packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)
    }

    private fun wantsPip(state: PlayerController.State) =
        state.current != null && state.isPlaying && state.hasVideo

    private fun pipParams(state: PlayerController.State): PictureInPictureParams {
        // Android принимает пропорции от 1:2,39 до 2,39:1.
        val aspect = (state.videoAspect ?: (16f / 9f)).coerceIn(0.42f, 2.38f)
        val builder = PictureInPictureParams.Builder()
            .setAspectRatio(Rational((aspect * 1000).roundToInt(), 1000))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            // С Android 12 система сама переводит в окно, когда уходишь на рабочий
            // стол жестом, — плавно, без рывка.
            builder.setAutoEnterEnabled(wantsPip(state))
            builder.setSeamlessResizeEnabled(false)
        }
        return builder.build()
    }

    private fun updatePip(state: PlayerController.State) {
        if (!pipSupported) return
        runCatching { setPictureInPictureParams(pipParams(state)) }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        // До Android 12 в окно переводим сами, когда уходят на рабочий стол.
        val state = PlayerController.state.value
        if (pipSupported && Build.VERSION.SDK_INT < Build.VERSION_CODES.S && wantsPip(state)) {
            runCatching { enterPictureInPictureMode(pipParams(state)) }
        }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        inPip.value = isInPictureInPictureMode
        // Окно закрыли крестиком (а не развернули обратно) — пауза, как у YouTube:
        // приложение уже не на экране.
        if (!isInPictureInPictureMode && !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            PlayerController.player?.pause()
        }
    }

    companion object {
        const val EXTRA_OPEN_PLAYER = "open_player"
        private const val MAX_SCREEN_HOLD_MS = 10 * 60_000L
    }
}
