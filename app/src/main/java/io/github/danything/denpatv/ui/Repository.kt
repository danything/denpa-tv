package io.github.danything.denpatv.ui

import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.danything.denpatv.DenpaApp
import io.github.danything.denpatv.data.BaseUrl
import io.github.danything.denpatv.data.DenpaApi
import io.github.danything.denpatv.data.DenpaEvent
import io.github.danything.denpatv.data.PlaybackOptions
import io.github.danything.denpatv.data.Recording
import io.github.danything.denpatv.data.RecordingList
import io.github.danything.denpatv.data.Removed
import io.github.danything.denpatv.data.Service
import io.github.danything.denpatv.data.Unauthorized
import io.github.danything.denpatv.data.denpaTooOld
import io.github.danything.denpatv.data.followEvents
import io.github.danything.denpatv.data.staleServices
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch
import java.net.URI

/**
 * 画面が使う denpa の窓口。一覧は画面をまたいで使うので (ライブの局の切り替え・録画を開く) ここに控える。
 * アクセストークンがあれば API・画像・映像のどれにも付ける
 */
class Repository(val app: DenpaApp, val base: URI, val token: String?) {
    val api = DenpaApi { token }

    var services: List<Service> = emptyList()
        private set
    private val list = RecordingList { api.recordings(base) }

    val recordings: List<Recording> get() = list.items

    /** 録画を読み直す (全部)。読めたら「続きを視聴」もそろえる (消えた・観終えた録画を消し、ほかの端末で観た位置に直す) */
    suspend fun refreshRecordings() {
        val fetchedAt = System.currentTimeMillis()
        list.refresh()
        val items = list.items
        app.scope.launch { app.watchNext.sync(items, fetchedAt) }
    }

    /**
     * 録画を閉じた・最後まで観た。「続きを視聴」に出す・直す・消す (Android 8.0 から)。
     * **観た位置を denpa に預けたあとに呼ぶ** (先に書くと、その間に読み直した一覧の古い続きで消しうる)
     */
    suspend fun watchNext(recording: Recording, positionMs: Long, durationMs: Long, finished: Boolean) {
        app.watchNext.stopped(recording, positionMs, durationMs, finished, url(recording.poster), token)
    }

    /**
     * 一覧が古くなった (追っかけで観た録画が録り終えた・エンコードが終わったかもしれない、denpa から `recordings` が来た)。
     * 一覧に戻ったら読み直す
     */
    @Volatile
    var recordingsStale = false

    /**
     * 観た位置を預けた (閉じた・裏に回った・観終えた)。一覧の観た割合のバーと未視聴の点を直すため、読み直してもらう。
     * denpa は観終えたときしか知らせない (途中で止めた位置では来ない) ので、手元から知らせる。
     * 一覧が出ていればすぐ (通知)、まだなら戻ったときに (`recordingsStale`)
     */
    fun positionSaved() {
        recordingsStale = true
        incoming.tryEmit(DenpaEvent.Changed("recordings"))
    }

    /** 局が古くなった (denpa から `services` / `programs` / `reservations` / `recordings` が来た。`staleServices`)。ライブを開いたら読み直す */
    var servicesStale = false

    /**
     * メニューの画面に戻ったら、左のメニュー (「ライブ」) にフォーカスする。ライブから戻ったとき — 戻るでいちばん上のメニューへ
     * (録画の一覧のカードにフォーカスすると、ライブに戻るにも左へ行き直すことになる)
     */
    var menuOnReturn = false

    /** 緊急地震速報の文と状態 (画面をまたいで持つ。受けて切り替えるのは DenpaTv.kt の `EewHandling`) */
    val eew = EewAlerts()

    /** 手元に置く番組表 (番組表の画面から観に行って戻っても残す) */
    val guide = GuideStore(api, base)

    /**
     * 番組表から観に行った (「視聴」「再生」) ときの、番組表のフォーカスの位置。戻ったら番組表がここにフォーカスし直す
     * (左のメニューにはフォーカスしない)。番組表が読んだら消す。
     * ライブの「番組表」と番組表のリンク (`denpa://guide`) も、ここに局と時刻を置いてメニューの画面へ戻る (番組表が出る)
     */
    var guideReturn: GuidePlace? = null

    /** 再生の画面で消した録画。録画の一覧に戻ったら、消す前の並びでその隣にフォーカスする */
    var focusOnReturn: Removed? = null

    /** 「続きを視聴」(テレビのホーム) のリンクから観た録画。録画の一覧に戻ったら、この録画が入っているカードにフォーカスする */
    var watchedOnReturn: Long? = null

    /** 消した録画を手元の一覧から抜く。消した録画と消す前の一覧を返す (隣は一覧の画面が決める) */
    fun forgetRecording(id: Long): Removed {
        app.scope.launch { app.watchNext.remove(id) }
        return Removed(id, list.remove(id))
    }

    /** 繋いだ denpa のバージョン (`api/health` の `version`)。確かめる前・届かなければ null */
    var denpaVersion by mutableStateOf<String?>(null)
        private set

    /** 繋いだ denpa が古すぎれば、画面 (録画の一覧の頭・設定) に出す1行 (`denpaTooOld`)。古くても止めない */
    var denpaWarning by mutableStateOf<String?>(null)
        private set

    /**
     * 繋いだ denpa のバージョンを確かめる。通知 (`api/events`) に繋がるたび (denpa を上げて立ち上げ直したときも) に1度。
     * 届かなければ前のまま
     */
    private suspend fun checkVersion() {
        val health = api.health(base) ?: return
        denpaVersion = health.version
        denpaWarning = denpaTooOld(health.version)?.also { Log.w(TAG, it) }
        // 観るときの決まりも聞き直す (メニューから外すものを変えたかもしれない)。届かなければ前のまま
        try {
            api.playbackOptions(base)?.let { optionsKnown = it }
        } catch (_: Unauthorized) {
            // 取り消されていれば、ほかの API が 401 で気付く
        }
    }

    /** 観るときの決まり (`DenpaApi.playbackOptions`)。聞けたものを控える */
    @Volatile
    private var optionsKnown: PlaybackOptions? = null

    /**
     * **観るときの決まり** (画質のメニューに並べるもの)。控えが無ければ聞く。届かない・打ち切った (`DenpaApi.playbackOptions` は 2.5 秒で打ち切る) ときは
     * `PlaybackOptions.FALLBACK` (控えないので、次に聞き直す)。アクセストークンが取り消されていれば `Unauthorized`。
     * 控えがあればそれをすぐ返し、裏で聞き直して控えを替える (`liveCodecs` は denpa の GPU がソフトウェアに降りている間などに変わるので、次に開いた画面から合わせる)
     */
    suspend fun playbackOptions(): PlaybackOptions {
        optionsKnown?.let { known ->
            app.scope.launch {
                try {
                    api.playbackOptions(base)?.let { optionsKnown = it }
                } catch (_: Unauthorized) {
                    // 取り消されていれば、ストリームのリクエストが 401 で気付く
                }
            }
            return known
        }
        return api.playbackOptions(base)?.also { optionsKnown = it } ?: PlaybackOptions.FALLBACK
    }

    /** denpa がデータ放送のページを持っているか (`DenpaApi.hasDataPage`)。分かったものを控える (denpa に繋ぎ直したら聞き直す) */
    @Volatile
    private var dataPageKnown: Boolean? = null

    /**
     * **denpa がデータ放送のページを持っているか。** 持っていない denpa (古いバージョン) なら、再生の画面に「データ放送」を出さない。
     * 控えが無ければ聞く。分からなければ false (控えないので、次に開いた画面で聞き直す)。アクセストークンが取り消されていれば `Unauthorized`
     */
    suspend fun dataPage(): Boolean {
        dataPageKnown?.let { return it }
        return api.hasDataPage(base)?.also { dataPageKnown = it } ?: false
    }

    /** 局だけ取り直す (いま放送中の番組が変わるので) */
    suspend fun refreshServices() {
        services = api.services(base)
        servicesStale = false
    }

    fun url(relative: String?): String? = relative?.let { BaseUrl.resolve(base, it)?.toString() }

    private val incoming = MutableSharedFlow<DenpaEvent>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** denpa の変化の通知。開いている画面が受けて読み直す (`listen` が繋いでいる間だけ流れる) */
    val events: SharedFlow<DenpaEvent> get() = incoming

    /** エンコード中の録画の進み (録画の id → 0..1)。カードに出す。しばらく届かなければ消す (失敗・取り消し) */
    val encoding = mutableStateMapOf<Long, Float>()
    private val encodingExpiry = mutableMapOf<Long, Job>()

    /**
     * denpa の通知 (`api/events`) に繋ぎっぱなしにする。**アプリが前に出ている間だけ** 呼ぶ (DenpaTv.kt)。
     * アクセストークンが効かなければ `onUnauthorized` (繋ぐ画面へ) を呼んで戻る。止めるまで戻らない
     */
    suspend fun listen(onUnauthorized: () -> Unit) {
        val url = BaseUrl.resolve(base, "api/events") ?: return
        coroutineScope {
            // 受けた通知はここ (呼ぶ側のスレッド = メイン) で仕分ける。繋ぐより先に受け始める (UNDISPATCHED)。
            // 後から受け始めると、すぐ繋がったときの `Opened` を `incoming` が受け手の無いまま捨て、denpa のバージョンを確かめないままになる
            // (バージョンが分からないと「実況」のボタンを出さない)
            val sorter = launch(start = CoroutineStart.UNDISPATCHED) { incoming.collect { sort(it) } }
            try {
                followEvents(url, token, onEvent = { incoming.tryEmit(it) }, warn = { Log.w(TAG, it) })
            } catch (_: Unauthorized) {
                onUnauthorized()
            } finally {
                sorter.cancel()
                encodingExpiry.values.forEach { it.cancel() }
                encodingExpiry.clear()
                encoding.clear()
            }
        }
    }

    private fun CoroutineScope.sort(event: DenpaEvent) {
        when (event) {
            // 切れていた間の通知は来ないので、どちらも古いかもしれない。denpa が上がったかもしれない
            DenpaEvent.Opened -> {
                recordingsStale = true
                servicesStale = true
                // denpa を上げたかもしれない (データ放送のページを持つようになった)
                dataPageKnown = null
                launch { checkVersion() }
            }
            is DenpaEvent.Changed -> {
                if (event.name == "recordings") recordingsStale = true
                if (staleServices(event.name)) servicesStale = true
            }
            is DenpaEvent.Encode -> {
                encodingExpiry.remove(event.recordingId)?.cancel()
                if (event.percent >= 1f) {
                    // エンコードが終わった。続く `recordings` で一覧が読み直される
                    encoding.remove(event.recordingId)
                } else {
                    encoding[event.recordingId] = event.percent
                    encodingExpiry[event.recordingId] = launch {
                        delay(ENCODING_EXPIRY_MS)
                        encoding.remove(event.recordingId)
                        encodingExpiry.remove(event.recordingId)
                    }
                }
            }
            // ライブの画面が受ける (その局を映していれば)
            is DenpaEvent.Yielded -> {}
            // 画面の外 (DenpaTv.kt の `EewHandling`) が受ける
            is DenpaEvent.Eew -> {}
        }
    }
}

/** エンコードしている間、denpa は 2 秒おきに進みを送る。これだけ来なければ止まったと見なす */
private const val ENCODING_EXPIRY_MS = 15_000L

private const val TAG = "DenpaEvents"
