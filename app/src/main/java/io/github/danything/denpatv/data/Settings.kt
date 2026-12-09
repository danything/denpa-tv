package io.github.danything.denpatv.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.dataStore by preferencesDataStore(name = "settings")

/** 繋ぐ先。`token` は家の外の denpa に登録したときだけ */
data class Connection(val server: String, val token: String?)

/**
 * 覚えておくもの: 繋ぐ先 (とアクセストークン)・ライブの画質と最後に観た局・CM を飛ばすか・録画の速さ・字幕・実況 (流すか・一覧を出すか)・音声 (名前とデュアルモノの側)・
 * データ放送を自動で受信するか・アップデートを確かめた時刻と、押して許可の画面へ送ったバージョン。
 *
 * **アクセストークンは暗号化せずアプリの領域に置く。** EncryptedSharedPreferences (androidx.security-crypto) は
 * 2025 年に全部非推奨になった。アプリの領域は他のアプリから読めず、アクセストークンは denpa の画面からいつでも外せる
 * (docs/libraries.md)
 */
class Settings(private val context: Context) {
    private val serverKey = stringPreferencesKey("server")
    private val tokenKey = stringPreferencesKey("token")
    private val lastServerKey = stringPreferencesKey("last_server")
    private val liveQualityKey = stringPreferencesKey("live_quality")
    private val skipCmKey = booleanPreferencesKey("skip_cm")
    private val lastServiceKey = longPreferencesKey("last_service")
    private val speedKey = floatPreferencesKey("playback_speed")
    private val subtitlesKey = booleanPreferencesKey("subtitles")
    private val jikkyoKey = booleanPreferencesKey("jikkyo")
    private val jikkyoListKey = booleanPreferencesKey("jikkyo_list")
    private val dataAutoKey = booleanPreferencesKey("data_auto_receive")
    private val audioKey = stringPreferencesKey("audio_label")
    private val dualMonoKey = stringPreferencesKey("dual_mono_side")
    private val updateCheckedKey = longPreferencesKey("update_checked_at")
    private val updateKey = stringPreferencesKey("update")
    private val installRequestKey = stringPreferencesKey("update_install_requested")
    private val installRequestAtKey = longPreferencesKey("update_install_requested_at")

    /** 繋ぐ先。まだ無ければ null */
    val connection: Flow<Connection?> = context.dataStore.data.map { prefs ->
        prefs[serverKey]?.let { Connection(it, prefs[tokenKey]) }
    }

    /** 前に繋いでいた先 (外れたあと、繋ぐ画面に最初から入れておく) */
    val lastServer: Flow<String?> = context.dataStore.data.map { it[lastServerKey] ?: it[serverKey] }

    /** `LiveQuality` の名前。未設定なら null (「自動」。denpa に選ばせる) */
    val liveQuality: Flow<String?> = context.dataStore.data.map { it[liveQualityKey] }

    /** 既定で飛ばす (denpa が CM の区切りをチャプターに書いた録画だけ効く) */
    val skipCm: Flow<Boolean> = context.dataStore.data.map { it[skipCmKey] ?: true }

    suspend fun connect(server: String, token: String?) {
        context.dataStore.edit {
            it[serverKey] = server
            it[lastServerKey] = server
            if (token == null) it.remove(tokenKey) else it[tokenKey] = token
        }
    }

    /** 繋ぐ先を忘れる (外したとき・アクセストークンが効かなくなったとき)。繋ぐ画面に戻る */
    suspend fun disconnect() {
        context.dataStore.edit {
            it.remove(serverKey)
            it.remove(tokenKey)
        }
        // データ放送の WebView に入れた Cookie (アクセストークンに結んだもの) も消す。次の繋ぎ先へ送らない
        runCatching { android.webkit.CookieManager.getInstance().removeAllCookies(null) }
    }

    /**
     * 録画の速さ。**端末ごとに覚える** (denpa のブラウザの再生と同じ)。好みは端末で違うので、
     * サーバに置く続きの位置とは分ける
     */
    val playbackSpeed: Flow<Float> = context.dataStore.data.map { knownSpeed(it[speedKey]) }

    suspend fun setPlaybackSpeed(speed: Float) {
        context.dataStore.edit { it[speedKey] = speed }
    }

    /** 最後に観ていた局。ライブを開くとまずそこが映る (denpa の画面のライブと同じ) */
    val lastService: Flow<Long?> = context.dataStore.data.map { it[lastServiceKey] }

    suspend fun setLastService(id: Long) {
        context.dataStore.edit { it[lastServiceKey] = id }
    }

    /** ライブの画質のメニューで選んだもの。null (「自動」) なら消す (自動で決まった画質は覚えない。開いた場所で変わる) */
    suspend fun setLiveQuality(quality: LiveQuality?) {
        context.dataStore.edit { if (quality == null) it.remove(liveQualityKey) else it[liveQualityKey] = quality.name }
    }

    /** 字幕を出すか。既定は出す。端末ごと (ブラウザの再生と同じく観ながら変える) */
    val subtitles: Flow<Boolean> = context.dataStore.data.map { it[subtitlesKey] ?: true }

    suspend fun setSubtitles(on: Boolean) {
        context.dataStore.edit { it[subtitlesKey] = on }
    }

    /**
     * 実況のコメントを流すか。既定は流さない。端末ごと (ブラウザの denpa の「実況」と同じく観ながら変える。設定の画面には置かない)。
     * 出すのは世帯の設定 (denpa の連携の「実況」) がオンのときだけ
     */
    val jikkyo: Flow<Boolean> = context.dataStore.data.map { it[jikkyoKey] ?: false }

    suspend fun setJikkyo(on: Boolean) {
        context.dataStore.edit { it[jikkyoKey] = on }
    }

    /** 実況のコメントの一覧を右に出すか。既定は出さない。端末ごと */
    val jikkyoList: Flow<Boolean> = context.dataStore.data.map { it[jikkyoListKey] ?: false }

    suspend fun setJikkyoList(on: Boolean) {
        context.dataStore.edit { it[jikkyoListKey] = on }
    }

    /**
     * データ放送を自動で受信するか (入口に自動起動の指定がある局・録画で、d を押す前から受信する。denpa の docs/stream.md「自動で受信する端末」)。
     * 端末ごと。選んでいなければ null で、既定は画面が決める (メモリの少ない端末はオフ、ほかはオン。`rememberDataAutoReceive`)
     */
    val dataAutoReceive: Flow<Boolean?> = context.dataStore.data.map { it[dataAutoKey] }

    suspend fun setDataAutoReceive(on: Boolean) {
        context.dataStore.edit { it[dataAutoKey] = on }
    }

    /** 最後に選んだ音声の名前 (「解説ステレオ」など)。同じ名前の音声があればそれで始める */
    val audioLabel: Flow<String?> = context.dataStore.data.map { it[audioKey] }

    suspend fun setAudioLabel(label: String?) {
        context.dataStore.edit { if (label == null) it.remove(audioKey) else it[audioKey] = label }
    }

    /**
     * デュアルモノで最後に選んだ側 (主音声・副音声・主+副)。**既定は主音声** (ブラウザの denpa が何もリクエストされないとき
     * 主音声を選ぶのと同じ)。次のデュアルモノの番組もこれで始める
     */
    val dualMonoSide: Flow<AudioSide> = context.dataStore.data.map { AudioSide.of(it[dualMonoKey]) ?: AudioSide.Main }

    suspend fun setDualMonoSide(side: AudioSide) {
        context.dataStore.edit { it[dualMonoKey] = side.wire }
    }

    suspend fun setSkipCm(skip: Boolean) {
        context.dataStore.edit { it[skipCmKey] = skip }
    }

    /** 最後に新しいバージョンを確かめた時刻 (エポック ms) と、そのとき見つけたバージョン (`Update` の JSON。無ければ null) */
    suspend fun lastUpdateCheck(): Pair<Long, String?> = context.dataStore.data.first().let {
        (it[updateCheckedKey] ?: 0L) to it[updateKey]
    }

    suspend fun setUpdateCheck(at: Long, update: String?) {
        context.dataStore.edit {
            it[updateCheckedKey] = at
            if (update == null) it.remove(updateKey) else it[updateKey] = update
        }
    }

    /** 押して許可の画面へ送ったバージョン (`InstallRequest`)。無ければ null */
    suspend fun installRequest(): InstallRequest? = context.dataStore.data.first().let { prefs ->
        prefs[installRequestKey]?.let { InstallRequest(it, prefs[installRequestAtKey] ?: 0L) }
    }

    suspend fun setInstallRequest(request: InstallRequest?) {
        context.dataStore.edit {
            if (request == null) {
                it.remove(installRequestKey)
                it.remove(installRequestAtKey)
            } else {
                it[installRequestKey] = request.version
                it[installRequestAtKey] = request.at
            }
        }
    }
}
