package io.github.danything.denpatv.data

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * **緊急地震速報の短い音** (1 秒ほど。放送の警報の音は使わない)。ブラウザの denpa (`src/lib/sound.ts` の `Outlet.alert`) と同じ形で、
 * 高さの違う 2 つの音を交互に 4 回。1 回は 0.2 秒で、0.05 秒あける。音の始まりと終わりでクリック音が出ないよう、10 ms で上げ下げする。
 *
 * **プレイヤーと別に鳴らす** (`AudioTrack`)。オーディオフォーカスは取らないので、映している番組の音は止めも小さくもしない。
 * 用途はメディア (番組の音と同じ音量で鳴る。テレビの音量を下げていれば小さく鳴る)
 */
object EewTone {
    /** 鳴らし始める。鳴らせなければ何もしない (文は出ている)。鳴らし終えたら `scope` で片付ける */
    fun play(scope: CoroutineScope) {
        val pcm = eewTonePcm()
        val track = try {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(EEW_TONE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build(),
                )
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(pcm.size * 2)
                .build()
        } catch (e: Exception) {
            Log.w(TAG, "緊急地震速報の音を鳴らせません: ${e.message}")
            return
        }
        try {
            track.write(pcm, 0, pcm.size)
            track.play()
        } catch (e: Exception) {
            Log.w(TAG, "緊急地震速報の音を鳴らせません: ${e.message}")
            track.release()
            return
        }
        scope.launch {
            // 取り消されても (アプリのスコープが閉じても) 放す
            try {
                delay(pcm.size * 1000L / EEW_TONE_RATE + RELEASE_GRACE_MS)
            } finally {
                track.release()
            }
        }
    }

    private const val TAG = "EewTone"

    /** 鳴らし終えてから片付けるまでの余り (ミリ秒) */
    private const val RELEASE_GRACE_MS = 500L
}

/** 音のサンプリング周波数 */
const val EEW_TONE_RATE = 48_000

/** 交互に鳴らす音の高さ (Hz) */
private val TONES = listOf(1320.0, 880.0, 1320.0, 880.0)

/** 1 つの音の長さと、次の音を始めるまで (秒) */
private const val TONE_S = 0.2
private const val STEP_S = 0.25

/** 鳴らし始めるまでの間と、上げ下げにかける長さ (秒) */
private const val LEAD_S = 0.02
private const val RAMP_S = 0.01

/** 音の大きさ (0..1)。ブラウザと同じ (リミッタの前の gain) */
private const val LEVEL = 0.25

/** 音の波形 (16 bit・モノラル・[EEW_TONE_RATE])。矩形波 */
fun eewTonePcm(): ShortArray {
    val length = ((LEAD_S + STEP_S * (TONES.size - 1) + TONE_S) * EEW_TONE_RATE).roundToInt()
    val pcm = ShortArray(length)
    TONES.forEachIndexed { index, frequency ->
        val start = ((LEAD_S + index * STEP_S) * EEW_TONE_RATE).roundToInt()
        val count = (TONE_S * EEW_TONE_RATE).roundToInt()
        val ramp = (RAMP_S * EEW_TONE_RATE).roundToInt()
        for (i in 0 until count) {
            val envelope = minOf(1.0, i.toDouble() / ramp, (count - i).toDouble() / ramp)
            val square = if (sin(2 * PI * frequency * i / EEW_TONE_RATE) >= 0) 1.0 else -1.0
            pcm[start + i] = (square * envelope * LEVEL * Short.MAX_VALUE).roundToInt().toShort()
        }
    }
    return pcm
}
