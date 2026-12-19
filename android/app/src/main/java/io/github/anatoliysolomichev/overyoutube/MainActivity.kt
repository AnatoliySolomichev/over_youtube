package io.github.anatoliysolomichev.overyoutube

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.anatoliysolomichev.overyoutube.ui.FeedScreen
import io.github.anatoliysolomichev.overyoutube.ui.FeedViewModel
import io.github.anatoliysolomichev.overyoutube.ui.OverYouTubeTheme
import io.github.anatoliysolomichev.overyoutube.ui.PcScreen

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            OverYouTubeTheme {
                val vm: FeedViewModel = viewModel()
                var screen by rememberSaveable { mutableStateOf("feed") }
                // Держатель состояния: вернувшись с «На ПК», лента стоит там же,
                // где её оставили.
                val saved = rememberSaveableStateHolder()
                saved.SaveableStateProvider(screen) {
                    when (screen) {
                        "pc" -> PcScreen(vm, onBack = { screen = "feed" })
                        else -> FeedScreen(vm, onOpenPc = { screen = "pc" })
                    }
                }
            }
        }
    }
}
