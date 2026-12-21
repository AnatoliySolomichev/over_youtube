package io.github.anatoliysolomichev.overyoutube

import android.app.Application
import io.github.anatoliysolomichev.overyoutube.local.LocalHub

/**
 * Приложение целиком: настройки и лента на телефоне нужны всем — экранам,
 * службе плеера, фоновым задачам и «Поделиться», — поэтому поднимаются
 * здесь, раньше любого из них.
 */
class OverYouTubeApp : Application() {
    override fun onCreate() {
        super.onCreate()
        AppSettings.load(this)
        LocalHub.init(this)
    }
}
