package io.github.anatoliysolomichev.overyoutube

import android.app.PictureInPictureParams
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Rational
import android.view.WindowManager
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
import io.github.anatoliysolomichev.overyoutube.ui.SettingsScreen
import io.github.anatoliysolomichev.overyoutube.ui.SomedayScreen
import io.github.anatoliysolomichev.overyoutube.ui.TagsScreen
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
        // Лента на телефоне — каналы проверяются и в фоне, раз в полчаса.
        lifecycleScope.launch {
            AppSettings.serverless.collect { on ->
                if (on) LocalWorker.schedule(this@MainActivity) else LocalWorker.cancel(this@MainActivity)
            }
        }
        setContent {
            OverYouTubeTheme {
                val vm: FeedViewModel = viewModel()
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
                                onBack = { screen = "feed" },
                                onOpenChannels = { channelsBack = "settings"; screen = "channels" },
                            )
                            "channels" -> ChannelsScreen(vm, onBack = { screen = channelsBack })
                            "player" -> PlayerScreen(
                                vm,
                                onBack = { screen = playerBack },
                                onArchive = { vm.prepareArchive(); archiveFor = it },
                            )
                            else -> FeedScreen(
                                vm,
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

    override fun onUserInteraction() {
        super.onUserInteraction()
        lastTouch = SystemClock.elapsedRealtime()
        updateScreenOn()
    }

    /**
     * Пока идёт видео, экран не гаснет — но не дольше, чем задано в настройках
     * (5 минут без касаний), потом гаснет как обычно у телефона, а звук играет
     * дальше. На паузе и со звуком без картинки — гаснет как обычно.
     */
    private fun updateScreenOn() {
        handler.removeCallbacks(recheckScreen)
        val state = PlayerController.state.value
        val minutes = AppSettings.screenOn.value
        val left = when {
            !state.isPlaying || !state.hasVideo || minutes == 0 -> 0L
            minutes == AppSettings.FOREVER -> Long.MAX_VALUE
            else -> minutes * 60_000L - (SystemClock.elapsedRealtime() - lastTouch)
        }
        if (left > 0) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            if (left != Long.MAX_VALUE) handler.postDelayed(recheckScreen, left)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    override fun onStart() {
        super.onStart()
        PlayerController.setForeground(true)
    }

    override fun onStop() {
        super.onStop()
        // Экран погас или приложение ушло в фон без окна поверх других —
        // играет один звук.
        PlayerController.setForeground(false)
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
    }
}
