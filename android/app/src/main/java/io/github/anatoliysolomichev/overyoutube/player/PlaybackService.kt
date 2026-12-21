package io.github.anatoliysolomichev.overyoutube.player

import android.app.PendingIntent
import android.content.Intent
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import io.github.anatoliysolomichev.overyoutube.MainActivity

/**
 * Игра в фоне: MediaSession вокруг общего плеера. Пока ролик играет, Media3
 * держит сервис на переднем плане и рисует уведомление с кнопками — экран
 * можно погасить, управлять из шторки, с экрана блокировки и с наушников.
 * «Следующий» там — «пропустить»: ролик уходит из ленты (SessionPlayer).
 */
@OptIn(UnstableApi::class)
class PlaybackService : MediaSessionService() {
    private var session: MediaSession? = null

    override fun onCreate() {
        super.onCreate()
        PlayerController.ensurePlayer(this)
        val player = checkNotNull(PlayerController.sessionPlayer)
        // Нажатие на уведомление открывает экран плеера.
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java)
                .putExtra(MainActivity.EXTRA_OPEN_PLAYER, true)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        // addSession обязателен: к сессии не подключается MediaController (экран
        // берёт плеер напрямую), и без этого Media3 не считает её своей — не
        // выводит службу на передний план и не рисует уведомление. Тогда Android
        // через минуту-другую в фоне останавливает игру.
        session = MediaSession.Builder(this, player).setSessionActivity(open).build()
            .also { addSession(it) }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    /** Приложение смахнули из недавних: если ничего не играет — выключаемся. */
    override fun onTaskRemoved(rootIntent: Intent?) {
        val player = session?.player
        if (player == null || !player.playWhenReady || player.mediaItemCount == 0) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        session?.release()
        session = null
        PlayerController.release()
        super.onDestroy()
    }
}
