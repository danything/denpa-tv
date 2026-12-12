package io.github.danything.denpatv.data

import android.media.session.PlaybackState
import androidx.media3.common.Player

/**
 * 録画・追っかけの再生を、OS の MediaSession で外 (Google Home・音声・ほかのアプリ) に見せるときの決まり (`ui/MediaSession.kt`)。
 * ここは Android の部品を作らない素の関数で、状態とできる操作を決めるだけ
 */
object MediaControl {
    /**
     * PlaybackState の状態。最後まで観た → 止めた (`STOPPED`)、エラーを出している → `ERROR`、止めている → `PAUSED`、
     * 流れている → `PLAYING`、読み込み中 → `BUFFERING`。`playerState` は Media3 の `Player.STATE_*`
     */
    fun state(playWhenReady: Boolean, playerState: Int, ended: Boolean, failed: Boolean): Int = when {
        ended -> PlaybackState.STATE_STOPPED
        failed -> PlaybackState.STATE_ERROR
        !playWhenReady -> PlaybackState.STATE_PAUSED
        playerState == Player.STATE_READY -> PlaybackState.STATE_PLAYING
        else -> PlaybackState.STATE_BUFFERING
    }

    /** 位置が進む速さ。流れている間だけ再生の速さで、ほかは 0 (受け取る側が位置を先へ進めないように) */
    fun speed(state: Int, speed: Float): Float = if (state == PlaybackState.STATE_PLAYING) speed else 0f

    /**
     * 外から受け付ける操作。再生・一時停止・シークと、リモコンの左右と同じ 10 秒の戻す・送る。
     * 前へ・次へはチャプターで動けるとき (`chapters`) だけ。最後まで観たら何も受け付けない (リモコンも終わりの操作バーだけになる)
     */
    fun actions(ended: Boolean, chapters: Boolean): Long {
        if (ended) return 0L
        val base = PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or
            PlaybackState.ACTION_SEEK_TO or PlaybackState.ACTION_REWIND or PlaybackState.ACTION_FAST_FORWARD
        return if (chapters) base or PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS else base
    }

    /** 尺を載せ直すか。尺はメタデータに入れるので、1 秒より小さい違いでは送り直さない (追っかけの録れた長さは伸びつづける) */
    fun durationChanged(shown: Long?, now: Long): Boolean = shown == null || kotlin.math.abs(now - shown) >= 1_000
}
