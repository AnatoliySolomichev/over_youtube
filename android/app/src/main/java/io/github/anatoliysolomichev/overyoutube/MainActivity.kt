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
import io.github.anatoliysolomichev.overyoutube.ui.HistoryScreen
import io.github.anatoliysolomichev.overyoutube.ui.SomedayScreen
import io.github.anatoliysolomichev.overyoutube.ui.TagsScreen
import io.github.anatoliysolomichev.overyoutube.someday.Someday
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
        // Недокачанное «Когда-нибудь» докачается, как появится Wi-Fi.
        Someday.schedule(this)
        setContent {
            OverYouTubeTheme {
                val vm: FeedViewModel = viewModel()
                val vmState by vm.state.collectAsStateWithLifecycle()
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
                // там же, где её оставили.
                val saved = rememberSaveableStateHolder()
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
                        )
                    }
                }

                archiveFor?.let { item ->
                    ArchiveDialog(
                        item = item,
                        profiles = vmState.meta.profiles,
                        defaultProfile = vmState.meta.defaultProfile,
                        knownTags = vmState.tags.orEmpty(),
                        onDismiss = { archiveFor = null },
                        onConfirm = { comment, profile ->
                            vm.archive(item, comment, profile)
                            // Решение по текущему ролику принято — плеер идёт к следующему.
                            // Похожий ролик в архив — текущий играет дальше.
                            if (PlayerController.state.value.current?.videoId == item.videoId) {
                                PlayerController.next()
                            }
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
