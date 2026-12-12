package io.github.danything.denpatv.ui

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import io.github.danything.denpatv.MainActivity
import io.github.danything.denpatv.data.MediaControl
import kotlinx.coroutines.delay

/**
 * 外から来た操作 (MediaSession の Callback。メインスレッドで呼ぶ)。**録画・追っかけの画面が、リモコンのキーと同じ関数につなぐ**
 * (元の TS から流しているときのリクエストし直し、戻して観に行った CM を飛ばし返さない決まりなどをそのまま通すため。ExoPlayer を直に動かさない)
 */
internal class SessionControls(
    val play: () -> Unit,
    val pause: () -> Unit,
    /** 録画の時刻 (ミリ秒) へ動く */
    val seekTo: (Long) -> Unit,
    /** 10 秒戻す (-1)・送る (1)。リモコンの左右と同じ */
    val step: (Int) -> Unit,
    /** チャプターの次へ・前へ。チャプターで動けなければ null (操作として出さない) */
    val next: (() -> Unit)? = null,
    val previous: (() -> Unit)? = null,
)

/**
 * **録画・追っかけを再生している間、OS の MediaSession (`android.media.session`) で番組名・尺・位置・再生中かを外に見せ、外からの操作を受ける**
 * (Google Home・音声など。ライブラリは足さない。docs/controls.md の「外からの操作」)。
 *
 * - 位置は録画の時刻 (`position`)。PlaybackState に位置・その時刻・速さを入れ、受け取る側が先へ進める。送り直すのは、再生・一時停止・読み込み・シーク・
 *   速さが変わったときと、`key` が変わったとき (ストリームをリクエストし直した・位置の基準が決まった) と、15 秒ごと (追っかけの伸びる尺とずれを直す)
 * - アプリが前に出ている間だけ有効にする。裏に回ると止める画面なので、外から再生させない
 * - 画面を閉じたら手放す
 */
@Composable
internal fun MediaSessionFor(
    player: Player,
    title: String,
    subtitle: String?,
    position: () -> Long,
    duration: () -> Long,
    ended: Boolean,
    failed: Boolean,
    key: Any?,
    controls: SessionControls,
) {
    val context = LocalContext.current
    val session = remember { newSession(context) }
    val current by rememberUpdatedState(controls)
    val read by rememberUpdatedState(Triple(position, duration, title to subtitle))
    val flags by rememberUpdatedState(ended to failed)
    val publisher = remember(session) {
        object {
            var shownDuration: Long? = null
            var shownTitle: Pair<String, String?>? = null

            fun publish() {
                val (pos, dur, names) = read
                val (isEnded, isFailed) = flags
                val length = dur().coerceAtLeast(0)
                if (names != shownTitle || MediaControl.durationChanged(shownDuration, length)) {
                    shownTitle = names
                    shownDuration = length
                    session.setMetadata(
                        MediaMetadata.Builder()
                            .putString(MediaMetadata.METADATA_KEY_TITLE, names.first)
                            .putString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE, names.first)
                            .apply { names.second?.let { putString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE, it) } }
                            // 尺が分からなければ入れない (0 を入れると長さ 0 と読まれる)
                            .apply { if (length > 0) putLong(MediaMetadata.METADATA_KEY_DURATION, length) }
                            .build(),
                    )
                }
                val state = MediaControl.state(player.playWhenReady, player.playbackState, isEnded, isFailed)
                session.setPlaybackState(
                    PlaybackState.Builder()
                        .setState(state, pos().coerceAtLeast(0), MediaControl.speed(state, player.playbackParameters.speed), SystemClock.elapsedRealtime())
                        .setActions(MediaControl.actions(isEnded, current.next != null))
                        .build(),
                )
            }
        }
    }
    DisposableEffect(session) {
        session.setCallback(
            object : MediaSession.Callback() {
                override fun onPlay() = current.play()
                override fun onPause() = current.pause()
                // 動かなかったとき (追っかけの 1 秒未満など) も、外の表示を今の位置に戻すため送り直す
                override fun onSeekTo(pos: Long) {
                    current.seekTo(pos)
                    publisher.publish()
                }
                override fun onRewind() = current.step(-1)
                override fun onFastForward() = current.step(1)
                override fun onSkipToNext() { current.next?.invoke() }
                override fun onSkipToPrevious() { current.previous?.invoke() }
            },
            Handler(Looper.getMainLooper()),
        )
        onDispose {
            session.isActive = false
            session.release()
        }
    }
    LifecycleStartEffect(session) {
        session.isActive = true
        publisher.publish()
        onStopOrDispose { session.isActive = false }
    }
    DisposableEffect(player, publisher) {
        val listener = object : Player.Listener {
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) = publisher.publish()
            override fun onPlaybackStateChanged(playbackState: Int) = publisher.publish()
            override fun onPlaybackParametersChanged(playbackParameters: PlaybackParameters) = publisher.publish()
            override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) = publisher.publish()
        }
        player.addListener(listener)
        onDispose { player.removeListener(listener) }
    }
    LaunchedEffect(publisher, ended, failed, key, controls.next != null) { publisher.publish() }
    LaunchedEffect(publisher) {
        while (true) {
            delay(PUBLISH_EVERY_MS)
            publisher.publish()
        }
    }
}

@Suppress("DEPRECATION")
private fun newSession(context: Context): MediaSession = MediaSession(context, "denpa-tv").apply {
    // Android 8.0 より前は、これが無いと外からの操作が届かない (8.0 からは常にこの扱い)
    setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS or MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS)
    // 外の再生中の表示から開いたら、このアプリを前に出す
    setSessionActivity(
        PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        ),
    )
}

/** 外に見せる位置を送り直す間隔 (ミリ秒)。ふだんは様子が変わったときに送り、これは追っかけの伸びる尺とずれを直すため */
private const val PUBLISH_EVERY_MS = 15_000L
