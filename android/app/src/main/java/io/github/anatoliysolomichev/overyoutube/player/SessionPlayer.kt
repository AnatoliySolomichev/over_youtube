package io.github.anatoliysolomichev.overyoutube.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.ForwardingSimpleBasePlayer
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import io.github.anatoliysolomichev.overyoutube.data.FeedItem

/**
 * Тот же ExoPlayer — для MediaSession и экранов, но с тем, чего он сам не
 * знает.
 *
 * «Следующий» значит «пропустить»: ролик не интересен — он уходит из ленты,
 * плеер идёт дальше (PlayerController.skip). Так работает кнопка «следующий
 * трек» на наушниках, в шторке, на экране блокировки и на самом видео — всё,
 * что идёт через MediaSession или экраны плеера. «Следующий» доступен всегда,
 * даже на последнем ролике и пока следующий ещё не подготовлен: иначе нажатие
 * на наушниках молча терялось бы.
 *
 * Ролик готовится или ждёт связь — ExoPlayer в это время стоит, а здесь видно
 * «догружается»: в уведомлении — нужный ролик, пауза на наушниках работает, и
 * Android не считает, что плеер бросили. ▶ продолжает с того же места
 * (PlayerController.resume).
 */
@OptIn(UnstableApi::class)
class SessionPlayer(player: Player, private val host: Host) : ForwardingSimpleBasePlayer(player) {
    interface Host {
        /** Ролик готовится или ждёт связь — скоро заиграет. */
        val busy: Boolean
        /** Ролик, который ещё готовится: в ExoPlayer пока прежний или пусто. */
        val pending: FeedItem?
        /** С какого места он пойдёт, мс. */
        fun resumeMs(item: FeedItem): Long
        fun onNext()
        /** play = false — подготовить, но не играть. */
        fun onPlay(play: Boolean)
    }

    /** Поменялось то, о чём ExoPlayer не сообщает: Host.busy или Host.pending. */
    fun refresh() = invalidateState()

    override fun getState(): State {
        val state = super.getState()
        val pending = host.pending
        if (pending == null && state.playlist.isEmpty()) return state
        val commands = state.availableCommands.buildUpon()
            .addAll(Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
        val builder = state.buildUpon()
        if (pending != null) {
            // Перематывать пока нечего, а перемотка ушла бы в прежний ролик.
            commands.removeAll(*SEEKS)
            val position = host.resumeMs(pending)
            builder.setPlaylist(listOf(placeholder(pending)))
                .setCurrentMediaItemIndex(0)
                .setContentPositionMs(position)
                .setContentBufferedPositionMs { position }
                .setTotalBufferedDurationMs { 0 }
        }
        // На паузе — тоже: связь оборвалась уже после неё, и это всё ещё просто
        // пауза, а не ошибка.
        if (state.playbackState == Player.STATE_IDLE && (host.busy || !state.playWhenReady)) {
            builder.setPlaybackState(Player.STATE_BUFFERING).setPlayerError(null)
        }
        return builder.setAvailableCommands(commands.build()).build()
    }

    private fun placeholder(item: FeedItem): MediaItemData =
        MediaItemData.Builder("pending:" + item.videoId)
            .setMediaItem(Sources.mediaItem(item))
            .setDurationUs(item.duration?.takeIf { it > 0 }?.let { it * C.MICROS_PER_SECOND } ?: C.TIME_UNSET)
            .setIsPlaceholder(true)
            .build()

    override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int): ListenableFuture<*> {
        if (seekCommand == Player.COMMAND_SEEK_TO_NEXT || seekCommand == Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM) {
            host.onNext()
            return Futures.immediateVoidFuture()
        }
        return super.handleSeek(mediaItemIndex, positionMs, seekCommand)
    }

    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        if (!playWhenReady) return super.handleSetPlayWhenReady(false)
        host.onPlay(play = true)
        return Futures.immediateVoidFuture()
    }

    override fun handleStop(): ListenableFuture<*> {
        // Ролик готовится или ждёт связь — без паузы он заиграл бы уже после «стоп».
        if (host.busy) player.pause()
        return super.handleStop()
    }

    override fun handlePrepare(): ListenableFuture<*> {
        host.onPlay(play = false)
        return Futures.immediateVoidFuture()
    }

    private companion object {
        val SEEKS = intArrayOf(
            Player.COMMAND_SEEK_TO_DEFAULT_POSITION,
            Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
            Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
            Player.COMMAND_SEEK_TO_PREVIOUS,
            Player.COMMAND_SEEK_TO_MEDIA_ITEM,
            Player.COMMAND_SEEK_BACK,
            Player.COMMAND_SEEK_FORWARD,
        )
    }
}
