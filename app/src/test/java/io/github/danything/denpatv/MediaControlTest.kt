package io.github.danything.denpatv

import android.media.session.PlaybackState
import androidx.media3.common.Player
import io.github.danything.denpatv.data.MediaControl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaControlTest {
    @Test
    fun 状態() {
        assertEquals(PlaybackState.STATE_PLAYING, MediaControl.state(true, Player.STATE_READY, ended = false, failed = false))
        assertEquals(PlaybackState.STATE_BUFFERING, MediaControl.state(true, Player.STATE_BUFFERING, ended = false, failed = false))
        // リクエストし直した直後 (読みはじめる前) も読み込み中
        assertEquals(PlaybackState.STATE_BUFFERING, MediaControl.state(true, Player.STATE_IDLE, ended = false, failed = false))
        assertEquals(PlaybackState.STATE_PAUSED, MediaControl.state(false, Player.STATE_READY, ended = false, failed = false))
        assertEquals(PlaybackState.STATE_PAUSED, MediaControl.state(false, Player.STATE_BUFFERING, ended = false, failed = false))
        // エラーを出していれば、止めていてもエラー
        assertEquals(PlaybackState.STATE_ERROR, MediaControl.state(false, Player.STATE_IDLE, ended = false, failed = true))
        // 最後まで観たら止めた扱い (ストリームを止めたあとも)
        assertEquals(PlaybackState.STATE_STOPPED, MediaControl.state(true, Player.STATE_ENDED, ended = true, failed = false))
        assertEquals(PlaybackState.STATE_STOPPED, MediaControl.state(false, Player.STATE_IDLE, ended = true, failed = true))
    }

    @Test
    fun 速さは流れている間だけ() {
        assertEquals(1.5f, MediaControl.speed(PlaybackState.STATE_PLAYING, 1.5f))
        assertEquals(0f, MediaControl.speed(PlaybackState.STATE_PAUSED, 1.5f))
        assertEquals(0f, MediaControl.speed(PlaybackState.STATE_BUFFERING, 1f))
        assertEquals(0f, MediaControl.speed(PlaybackState.STATE_STOPPED, 1f))
    }

    @Test
    fun 受け付ける操作() {
        val plain = MediaControl.actions(ended = false, chapters = false)
        for (action in listOf(PlaybackState.ACTION_PLAY, PlaybackState.ACTION_PAUSE, PlaybackState.ACTION_PLAY_PAUSE, PlaybackState.ACTION_SEEK_TO, PlaybackState.ACTION_REWIND, PlaybackState.ACTION_FAST_FORWARD)) {
            assertTrue(plain and action != 0L)
        }
        // チャプターが無ければ前へ・次へは出さない (追っかけ・チャプターの無い録画)
        assertEquals(0L, plain and PlaybackState.ACTION_SKIP_TO_NEXT)
        assertEquals(0L, plain and PlaybackState.ACTION_SKIP_TO_PREVIOUS)
        val chaptered = MediaControl.actions(ended = false, chapters = true)
        assertTrue(chaptered and PlaybackState.ACTION_SKIP_TO_NEXT != 0L)
        assertTrue(chaptered and PlaybackState.ACTION_SKIP_TO_PREVIOUS != 0L)
        // 最後まで観たら何も受け付けない
        assertEquals(0L, MediaControl.actions(ended = true, chapters = true))
        // 止めるはリモコンにも無いので受け付けない
        assertEquals(0L, chaptered and PlaybackState.ACTION_STOP)
    }

    @Test
    fun 尺を載せ直すのは1秒から() {
        assertTrue(MediaControl.durationChanged(null, 0))
        assertFalse(MediaControl.durationChanged(60_000, 60_500))
        assertTrue(MediaControl.durationChanged(60_000, 61_000))
        assertTrue(MediaControl.durationChanged(60_000, 59_000))
    }
}
