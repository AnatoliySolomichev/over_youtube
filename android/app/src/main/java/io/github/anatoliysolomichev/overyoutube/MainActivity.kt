package io.github.anatoliysolomichev.overyoutube

import android.app.PictureInPictureParams
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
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
import io.github.anatoliysolomichev.overyoutube.ui.SomedayScreen
import io.github.anatoliysolomichev.overyoutube.ui.TagsScreen
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    /** Пришли из уведомления плеера — открыть экран плеера. */
    private val openPlayer = mutableStateOf(false)

    /** Окно поверх других приложений (картинка в картинке): видно только видео. */
    private val inPip = mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        openPlayer.value = intent?.getBooleanExtra(EXTRA_OPEN_PLAYER, false) == true
        // Недокачанное «Когда-нибудь» докачается, как появится Wi-Fi.
        Someday.schedule(this)
        // Играет видео — свернул приложение, и оно продолжается в окне поверх
        // других; на паузе приложение сворачивается как обычно.
        lifecycleScope.launch { PlayerController.state.collect(::updatePip) }
        setContent {
            OverYouTubeTheme {
                val vm: FeedViewModel = viewModel()
                val player by PlayerController.state.collectAsStateWithLifecycle()
                var screen by rememberSaveable { mutableStateOf("feed") }
                // Куда вернуться из плеера: в ленту, на «На ПК» или в историю.
                var playerBack by rememberSaveable { mutableStateOf("feed") }
                var archiveFor by remember { mutableStateOf<FeedItem?>(null) }
                val openPlayerFrom = { from: String -> playerBack = from; screen = "player" }

                LaunchedEffect(openPlayer.value) {
                    if (openPlayer.value) {
                        if (screen != "player") openPlayerFrom(screen)
                        openPlayer.value = false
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
                            "archive" -> ArchiveScreen(vm, onBack = { screen = "feed" })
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
                                onOpenArchive = { screen = "archive" },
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
