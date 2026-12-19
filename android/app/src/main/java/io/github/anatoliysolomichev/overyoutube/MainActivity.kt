package io.github.anatoliysolomichev.overyoutube

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.anatoliysolomichev.overyoutube.data.FeedItem
import io.github.anatoliysolomichev.overyoutube.player.PlayerController
import io.github.anatoliysolomichev.overyoutube.ui.ArchiveDialog
import io.github.anatoliysolomichev.overyoutube.ui.FeedScreen
import io.github.anatoliysolomichev.overyoutube.ui.FeedViewModel
import io.github.anatoliysolomichev.overyoutube.ui.OverYouTubeTheme
import io.github.anatoliysolomichev.overyoutube.ui.PcScreen
import io.github.anatoliysolomichev.overyoutube.ui.PlayerScreen

class MainActivity : ComponentActivity() {
    /** Пришли из уведомления плеера — открыть экран плеера. */
    private val openPlayer = mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        openPlayer.value = intent?.getBooleanExtra(EXTRA_OPEN_PLAYER, false) == true
        setContent {
            OverYouTubeTheme {
                val vm: FeedViewModel = viewModel()
                val vmState by vm.state.collectAsStateWithLifecycle()
                var screen by rememberSaveable { mutableStateOf("feed") }
                var archiveFor by remember { mutableStateOf<FeedItem?>(null) }

                LaunchedEffect(openPlayer.value) {
                    if (openPlayer.value) {
                        screen = "player"
                        openPlayer.value = false
                    }
                }

                // Держатель состояния: вернувшись с другого экрана, лента стоит
                // там же, где её оставили.
                val saved = rememberSaveableStateHolder()
                saved.SaveableStateProvider(screen) {
                    when (screen) {
                        "pc" -> PcScreen(vm, onBack = { screen = "feed" })
                        "player" -> PlayerScreen(
                            onBack = { screen = "feed" },
                            onArchive = { vm.prepareArchive(); archiveFor = it },
                        )
                        else -> FeedScreen(
                            vm,
                            onOpenPc = { screen = "pc" },
                            onOpenPlayer = { screen = "player" },
                        )
                    }
                }

                archiveFor?.let { item ->
                    ArchiveDialog(
                        item = item,
                        profiles = vmState.meta.profiles,
                        defaultProfile = vmState.meta.defaultProfile,
                        onDismiss = { archiveFor = null },
                        onConfirm = { comment, profile ->
                            vm.archive(item, comment, profile)
                            // Решение принято — плеер идёт к следующему ролику.
                            PlayerController.next()
                            archiveFor = null
                        },
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra(EXTRA_OPEN_PLAYER, false)) openPlayer.value = true
    }

    companion object {
        const val EXTRA_OPEN_PLAYER = "open_player"
    }
}
