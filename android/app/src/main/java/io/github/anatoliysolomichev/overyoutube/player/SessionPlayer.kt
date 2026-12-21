package io.github.anatoliysolomichev.overyoutube.player

import androidx.annotation.OptIn
import androidx.media3.common.ForwardingSimpleBasePlayer
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture

/**
 * Тот же ExoPlayer, но «следующий» значит «пропустить»: ролик не интересен —
 * он уходит из ленты, плеер идёт дальше (PlayerController.skip). Так работает
 * кнопка «следующий трек» на наушниках, в шторке, на экране блокировки и на
 * самом видео — всё, что идёт через MediaSession или экраны плеера.
 *
 * «Следующий» доступен всегда, даже на последнем ролике и пока следующий ещё
 * не подготовлен: иначе нажатие на наушниках молча терялось бы.
 */
@OptIn(UnstableApi::class)
class SessionPlayer(player: Player, private val onSkip: () -> Unit) : ForwardingSimpleBasePlayer(player) {
    override fun getState(): State {
        val state = super.getState()
        if (state.playlist.isEmpty()) return state
        return state.buildUpon()
            .setAvailableCommands(
                state.availableCommands.buildUpon()
                    .addAll(Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
                    .build()
            )
            .build()
    }

    override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int): ListenableFuture<*> {
        if (seekCommand == Player.COMMAND_SEEK_TO_NEXT || seekCommand == Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM) {
            onSkip()
            return Futures.immediateVoidFuture()
        }
        return super.handleSeek(mediaItemIndex, positionMs, seekCommand)
    }
}
