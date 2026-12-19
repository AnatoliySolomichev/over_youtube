package io.github.anatoliysolomichev.overyoutube

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import io.github.anatoliysolomichev.overyoutube.ui.FeedScreen
import io.github.anatoliysolomichev.overyoutube.ui.OverYouTubeTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            OverYouTubeTheme {
                FeedScreen()
            }
        }
    }
}
