package io.github.danything.denpatv.ui

import androidx.annotation.OptIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.text.buildAnnotatedString
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import io.github.danything.denpatv.R
import io.github.danything.denpatv.data.CaptionPaths
import io.github.danything.denpatv.data.AirClock
import io.github.danything.denpatv.data.AirTime
import io.github.danything.denpatv.data.Chase
import io.github.danything.denpatv.data.JikkyoFeed
import io.github.danything.denpatv.data.Kakolog
import io.github.danything.denpatv.data.ChaseEnd
import io.github.danything.denpatv.data.DenpaEvent
import io.github.danything.denpatv.data.EewBack
import io.github.danything.denpatv.data.EMPTY_STREAM_MESSAGE
import io.github.danything.denpatv.data.LiveQuality
import io.github.danything.denpatv.data.PlaybackLookup
import io.github.danything.denpatv.data.Recording
import io.github.danything.denpatv.data.RecordingCommand
import io.github.danything.denpatv.data.Reconnect
import io.github.danything.denpatv.data.SEEK_STEP_MS
import io.github.danything.denpatv.data.Unauthorized
import io.github.danything.denpatv.data.chaseEnd
import io.github.danything.denpatv.data.recordingCommand
import io.github.danything.denpatv.data.resyncAfterSpeedChange
import io.github.danything.denpatv.data.withBusyAdvice
import io.github.danything.denpatv.data.NO_PLAYABLE_MESSAGE
import io.github.danything.denpatv.data.Playable
import io.github.danything.denpatv.data.codecQuery
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch

/**
 * **追っかけ再生** (録画中の録画)。denpa の `GET api/recordings/<id>/chase` で、伸びているファイルを流してもらう。
 * ブラウザの追っかけと同じく、続きの位置があればそこから (無ければ頭から)。
 *
 * - 画質は開くたびに「自動」から (denpa が選ぶ)。操作の列で変えられ、選んだものは開いている間だけ (ブラウザの追っかけと同じ)
 * - 流しっぱなしの1本でシークできないので、**位置を変えるときはリクエストし直す** (`Chase`)。左右・シークバーで 10 秒ずつ、
 *   続けて押したぶんはまとめてリクエストする。シークバーの長さは録れた長さ (いま − 放送の始まり)
 * - 最新の近くまで来たら、ライブのようにそのまま観つづける (勝手に飛ばない)。速くして観ていたら等速に戻す。
 *   操作の列の「最新」で最新の少し手前へ
 * - 録り終えて最後まで来たら「最後まで観ました」
 * - **観ている間にエンコードが終わったら、ファイルの再生へ移る** (`onEncoded`。位置は引き継ぐ)。denpa の `recordings` の通知のたびに
 *   `GET api/recordings/<id>` の `state` で録り終えたかを聞き、録画の再生がエンコード済みのファイルを開くか (`playback`) を見る (`Chase.handOff`)
 * - **切れたら (エラー・録り終える前にストリームが閉じた・10 秒進まない) いた位置からリクエストし直す** (`Recovery`。ライブと同じ決まり)。
 *   H.264 / AV1 は番組が替わって映像・音声・字幕の並び (PMT) が変わったところでも denpa が閉じる。閉じるのは届いたぶんを観終えてからなので、
 *   観ていた位置からリクエストし直せばよい (denpa は変わったところの近くをリクエストされたら、変わったところから流す)
 * - H.264 / AV1 を denpa がエンコードできないと (ffmpeg が降りた・録画を読めない)、空の 200 が返る。映る前に終わった・空だったら
 *   何度か (`Reconnect.FEW`) リクエストし直し、続いたらそう出す
 * - H.264 / AV1 は denpa の変換の枠を使う。埋まっていると 503 で断られる (`Reconnect.Verdict.Busy`)。何度かだけリクエストし直し、
 *   諦めたら「サーバが混んでいます」と出して、MPEG-2 をデコードできる端末なら MPEG-2 を勧める (`withBusyAdvice`)
 *
 * キーは録画の再生と同じ (左右で 10 秒、決定で止める・動かす、下でシークバー、上・Menu で操作の列、決定の長押しと情報キーで詳細)。
 * 止めたまま操作バーが閉じたら、録画の再生と同じく「一時停止」と位置のバーを出す
 */
@OptIn(UnstableApi::class)
@Composable
fun ChasePlayerScreen(
    repo: Repository,
    recording: Recording,
    onLeave: () -> Unit,
    onUnauthorized: () -> Unit,
    /** リンクで位置を指定して開いた (`resumeMs` はリンクの位置。観はじめの通知で「続きから」と言わない) */
    linked: Boolean,
    /** エンコードが終わった。読み直した録画 (続きの位置はいまの位置) をファイルの再生で開く */
    onEncoded: (Recording) -> Unit,
) {
    val chase = recording.chase ?: return Centered("追っかけ再生できません")
    // 追っかけの画質は開くたびに「自動」から。選んだものは開いている間だけ (ブラウザの追っかけと同じ)
    val (selection, pick) = rememberChaseSelection(repo) ?: return
    /** 選んでいる画質。null は「自動」(denpa に選ばせる。`codecQuery`) */
    val quality = selection.choice
    /** denpa に伝える、再生できる形式。端末の側で再生できなかったものは、この画面を開いている間だけ外す */
    var playable by remember { mutableStateOf(Playable.of(repo.app.decoders)) }
    val clock = remember { TsClock() }
    fun recorded() = Chase.recordedMs(recording.startAt, System.currentTimeMillis())
    /** リクエストした位置 (ミリ秒)。再生の位置はこれ + プレーヤーの位置 */
    var from by remember { mutableLongStateOf(Chase.clamp(recording.resumeMs ?: 0L, recorded())) }
    /** 同じ位置でリクエストし直すとき (止めていて繋がりが切れた・繋ぎ直す) に増やす */
    var attempt by remember { mutableIntStateOf(0) }
    /** 左右で動かしている途中の行き先 (まとめてリクエストする) */
    var pending by remember { mutableStateOf<Long?>(null) }
    /*
     * **切れた・止まったら、いた位置からリクエストし直す** (`Recovery`。ブラウザの追っかけと同じ)。ストリームが終わったときは、録り終えたのか
     * 切れたのかを denpa に聞いてから (下の `onPlaybackStateChanged`)
     */
    // `streamed` は流れている形式 (応答ヘッダ `X-Denpa-Codec`)。溜め方はプレーヤーがこれで替える
    val (player, error, dualMono, recovery, streamed) = rememberPlayer(
        repo,
        Buffering.Live,
        onUnauthorized,
        clock,
        ReconnectPlan("chase 録画 ${recording.id}", stream = true) { p ->
            from = pending ?: (from + p.currentPosition)
            pending = null
            attempt++
        },
        // 自動で denpa が選んだものを端末で再生できなければ、外していまの位置からリクエストし直す
        unplayable = { p, failed ->
            if (quality != null) {
                false
            } else {
                from = pending ?: (from + p.currentPosition)
                pending = null
                playable = playable.without(failed)
                true
            }
        },
    )
    val flasher = rememberFlash()
    val (overlay, flash) = flasher
    val scope = rememberCoroutineScope()
    /** 映る前に終わるのが続いた (エンコードを断られた空の 200 など)。リクエストし直すまで、ふつうのエラーの代わりにそう出す */
    var refused by remember { mutableStateOf(false) }
    /** 追っかけのエンドポイントが 404 を返した (録画が無い・まだ何も録れていない)。リクエストし直すまで、ふつうのエラーの代わりに `Chase.NOT_FOUND` を出す */
    var notFound by remember { mutableStateOf(false) }
    // 一覧の「録画中」は古くなる (録り終える・エンコードが終わる)。戻ったら読み直してもらう
    DisposableEffect(Unit) { onDispose { repo.recordingsStale = true } }

    fun position() = pending ?: (from + player.currentPosition)
    /**
     * 画質を替えるときの位置と行き先。**画質が替わってから**、ここからリクエストし直す — 押したときに `from` を替えると、新しい画質が届く前に
     * 古い画質で一度リクエストし直してしまう (denpa に再エンコードを2回させる)。替える前の位置を覚えておく
     */
    val switchedAt = remember { mutableStateOf<Pair<Long, LiveQuality?>?>(null) }
    val codec = rememberCodecSwitching(player, selection, streamed, if (refused) "denpa で変換できませんでした" else error, flash, store = { pick(it) }) { target ->
        switchedAt.value = position() to target
    }
    /** 裏に回ったときの位置 (`OnBackground`)。戻ったらここからリクエストし直す。裏に回っていなければ null */
    var stoppedAt by remember { mutableStateOf<Long?>(null) }
    // 元の TS の字幕。映像をリクエストし直したら、字幕もいまの位置からリクエストし直す
    val captions = rememberRawCaptions(
        repo,
        player,
        clock,
        // 裏に回っている間は字幕のストリームも閉じる
        path = CaptionPaths.recording(recording.id).takeIf { streamed == LiveQuality.Raw && stoppedAt == null },
        generation = from to attempt,
        fromMs = { from + player.currentPosition },
        onUnauthorized = onUnauthorized,
    )
    // 実況のコメント。放送時刻 W は元の TS の頭の放送時刻 + 元の TS の頭からの位置。過去ログは 10 分より前を 5 分おきに取り足し、新しいところはライブの受け口から受ける
    val jikkyo = rememberRecordingJikkyo(repo, recording.id, flash, onUnauthorized, receives = true) { j ->
        Pair(
            AirClock { AirTime.chase(j.head, position()) },
            JikkyoPast(j.head, { System.currentTimeMillis() - Kakolog.LAG_MS }, every = JikkyoFeed.REFRESH_MS),
        )
    }
    // デュアルモノの主・副は、元の TS のときだけ配り直す (変換した追っかけは denpa が選んだ1つだけをエンコードする。下の `baked`)
    val tracks = rememberTracks(repo, player, flash, captions, dualMono, denpaAudios = recording.audios.takeIf { streamed == LiveQuality.Raw }.orEmpty())
    // 変換した追っかけの音声は denpa にリクエストして選ぶ (`?audio=<id>`)。替えたら、いまの位置からリクエストし直す
    val baked = rememberBakedAudio(repo, recording.audios.takeIf { quality != LiveQuality.Raw }.orEmpty(), key = recording.id) { label ->
        from = position()
        flash(label)
    }

    /** 詳細から消した (閉じるときに観た位置を預けない。「続きを視聴」に戻さない) */
    var deleted by remember { mutableStateOf(false) }
    var at by remember { mutableLongStateOf(from) }
    var length by remember { mutableLongStateOf(recorded()) }
    var playing by remember { mutableStateOf(true) }
    val ui = rememberPlayerBar(onLeave, playing)
    var bar by ui::bar
    var details by ui::details
    var ended by remember { mutableStateOf(false) }
    /** 止めたとき。長く止めたら、動かすときにリクエストし直す (止めている間に繋がりが切れるので) */
    var pausedAt by remember { mutableLongStateOf(0L) }
    val speed by repo.app.settings.playbackSpeed.collectAsState(initial = 1f)
    /** リクエストし直してから映りはじめたか (映る前に終わった・壊れたなら、denpa がエンコードを断った空の返事) */
    var started by remember { mutableStateOf(false) }
    /** 最新に追いついて等速に戻したか (速さの設定はそのまま。リクエストし直したらまた速く) */
    var caughtUp by remember { mutableStateOf(false) }
    LaunchedEffect(player, speed, caughtUp) { player.setPlaybackSpeed(if (caughtUp) 1f else speed) }
    /**
     * 流れている最中に速さを変えたら、今の位置からリクエストし直す (録画の再生の `resyncAfterSpeedChange` と同じ手当て。
     * 流しっぱなしの1本はシークできないので、飛び直す代わりにリクエストし直す)。追いついて等速に戻すときはしない
     */
    var lastSpeed by remember { mutableFloatStateOf(speed) }
    LaunchedEffect(speed) {
        if (!caughtUp && resyncAfterSpeedChange(lastSpeed, speed, player.isPlaying)) {
            from = position()
            attempt++
        }
        lastSpeed = speed
    }

    LaunchedEffect(from, quality, playable, attempt, baked.ready, baked.audio?.id, codec.chosen) {
        if (!baked.ready) return@LaunchedEffect
        // 選んだ画質が覚えている画質に届くまではリクエストしない (ライブと同じ)
        if (codec.chosen != quality) return@LaunchedEffect
        // 端末の側で再生できなかったものを外していって、再生できるものが無くなった (「再生できる形式がありません」を出す)
        if (quality == null && playable.empty) return@LaunchedEffect player.stop()
        // 画質を替えたリクエストでだけ使う。替えるたびに覚え直し、使ったら消すので、あとの再リクエスト (左右・繋ぎ直し) の位置は巻き戻さない
        switchedAt.value?.takeIf { it.second == quality }?.let { (at, _) ->
            switchedAt.value = null
            // 位置を替えると、このリクエストをやり直す (そちらでリクエストする)
            if (at != from) {
                from = at
                return@LaunchedEffect
            }
        }
        val url = repo.url(Chase.url(chase, codecQuery(quality, playable), from, baked.audio)) ?: return@LaunchedEffect
        caughtUp = false
        started = false
        refused = false
        notFound = false
        recovery.requested()
        player.load(url, quality?.mime)
        codec.requested(quality)
    }
    LaunchedEffect(Unit) {
        val resume = recording.resumeMs ?: 0L
        flash(
            buildAnnotatedString {
                append("録画中  ")
                appendBroadcast(recording.title)
                append(
                    "\n" + when {
                        linked -> "${position(from)} から  "
                        resume > 0 -> "続きから (${position(from)})  "
                        else -> ""
                    } + SEEK_HINT,
                )
            },
        )
    }
    // 位置と録れた長さを取り直す。最新に追いついたら等速に
    LaunchedEffect(player) {
        while (true) {
            at = position()
            length = recorded()
            playing = player.playWhenReady
            if (!caughtUp && speed != 1f && player.isPlaying && Chase.atEdge(at, length)) {
                caughtUp = true
                flash("最新に追いつきました (等速に戻します)")
            }
            delay(500)
        }
    }
    // 続けて押した左右は、止まってから1度だけリクエストし直す
    LaunchedEffect(pending) {
        val target = pending ?: return@LaunchedEffect
        delay(STEP_SETTLE_MS)
        from = target
        attempt++
        pending = null
    }

    val scheduled = recording.endAt?.let { (it - recording.startAt) / 1000.0 } ?: 0.0
    /**
     * 観た位置を預ける。尺は予定の長さ (録画中は分からない。最新の近くで「観終えた」と消されないように)。
     * 閉じた・観終えたとき (`stopped`) は「続きを視聴」も直す。追っかけは元の TS なので `source` は `ts`
     */
    suspend fun send(atMs: Long, finished: Boolean) {
        val seconds = atMs / 1000.0
        repo.api.saveResume(repo.base, recording.id, seconds, if (finished) seconds else scheduled, "ts")
    }
    fun save(atMs: Long, finished: Boolean = false, stopped: Boolean = finished) {
        repo.app.scope.launch {
            send(atMs, finished)
            if (stopped) {
                repo.watchNext(recording, atMs, (scheduled * 1000).toLong(), finished)
                repo.positionSaved()
            }
        }
    }
    LaunchedEffect(player) {
        while (true) {
            delay(SAVE_EVERY_MS)
            if (player.isPlaying) save(position())
        }
    }
    DisposableEffect(Unit) {
        onDispose {
            // 裏に回ったまま閉じたときは、止めた位置 (止めたあとのプレーヤーの位置には頼らない)
            val at = stoppedAt ?: position()
            if (!ended && !deleted && at > 0) save(at, stopped = true)
        }
    }
    // 緊急地震速報でライブへ移るとき (観た位置は上で預ける)。「元に戻す」でここへ戻る
    EewTarget(repo.eew, watching = { null }, here = { EewBack.Watch(recording.id, stoppedAt ?: position()) })
    /*
     * **裏に回ったら止めて denpa から降り、観た位置を預ける** (ホーム・別のアプリ。エンコードしている追っかけなら denpa のエンコーダも空く)。
     * 流しっぱなしの1本なので、戻ったら止めた位置からリクエストし直して続ける
     */
    OnBackground(
        onStop = {
            if (ended) return@OnBackground
            val at = position()
            pending = null
            stoppedAt = at
            if (at > 0) save(at, stopped = true)
            player.stop()
        },
        onStart = {
            val at = stoppedAt ?: return@OnBackground
            stoppedAt = null
            from = at
            attempt++
        },
    )
    // 下のリスナーは player ごとに1度作るので、流れている形式は今の値を読む (作ったときの値のままにしない)
    val streamedNow by rememberUpdatedState(streamed)
    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlaying) started = true
            }

            /*
             * 録り終えて最後まで読んだら、denpa が閉じる。**それ以外で閉じたのは切れた** (denpa の入れ替え・再エンコード) ので、
             * まだ録っているか・尻まで観たかを denpa に聞いて、切れたのならいた位置からリクエストし直す (`chaseEnd`)
             */
            override fun onPlaybackStateChanged(state: Int) {
                if (state != Player.STATE_ENDED || ended) return
                /*
                 * 映る前に終わった: H.264 / AV1 のエンコードを断られた (空の 200) か、番組が替わって作り直したすぐあとにまた閉じた。録り終えたのではない。
                 * denpa の docs/api.md のとおりリクエストし直し、何度か (`Reconnect.FEW`) 続いたら諦めてそう出す
                 */
                if (!started && streamedNow != LiveQuality.Raw) {
                    if (!recovery.retry("ended 映る前に終わった (位置 ${position() / 1000} 秒)", Reconnect.Verdict.RetryFew)) refused = true
                    return
                }
                val at = position()
                val pictured = recovery.pictured
                val played = recovery.playedSeconds()
                val asked = from to attempt
                scope.launch {
                    val (still, duration) = try {
                        // 録画の状態だけ読む (消した録画は null。録り終えたものとして扱う)
                        val fresh = repo.api.recordingState(repo.base, recording.id)
                        (fresh?.recording ?: false) to fresh?.durationMs
                    } catch (_: Unauthorized) {
                        return@launch onUnauthorized()
                    } catch (_: Exception) {
                        // 聞けない: denpa が入れ替わっている最中
                        null to null
                    }
                    // 聞いている間に位置を変えた・閉じた
                    if (ended || asked != (from to attempt)) return@launch
                    val end = chaseEnd(still, at, duration, pictured)
                    if (end == ChaseEnd.Lost && recovery.retry("ended ストリームが終わった (録画中=$still 位置 ${at / 1000} 秒 / ${duration?.div(1000)} 秒、映して $played 秒)")) {
                        return@launch
                    }
                    ended = true
                    bar = null
                    save(at, finished = true)
                }
            }

            override fun onPlayerError(e: PlaybackException) {
                // 繋ぎ直さずに止まる (`Reconnect.Verdict.GiveUp`)。ふつうの 404 の文の代わりに、追っかけの 404 の意味で言う。
                // 空の返事 (エンコードを断られた) は、ほかの読めないものと同じく何度かリクエストし直してから出す (`rememberPlayer`。下の `shownError`)
                if ((e.cause as? HttpDataSource.InvalidResponseCodeException)?.responseCode == 404) notFound = true
            }
        }
        player.addListener(listener)
        onDispose { player.removeListener(listener) }
    }

    /*
     * **エンコードが終わったら、ファイルの再生へ移る** (denpa の docs/api.md「録画の状態」)。ファイルなら denpa に変換させずに済み、
     * CM 飛ばし・チャプターも揃う。`recordings` の通知 (とその間に切れていた通知の繋ぎ直し) のたびに聞く — ブラウザの追っかけと同じ。
     * 通知は続けて来るので、まとめて1回 (1 秒待つ)。録り終えていたら (`state`) 一覧と観方 (`playback`) を読み直し、録画の再生がエンコード済みのファイルを開くなら受け取る
     * (`Chase.handOff`)。`encoded` は見ない (エンコード済みがあっても、この端末でデコードできるとは限らない)
     */
    /** エンコードが終わって、ファイルの再生へ渡す録画。移れる合間 (下) を待っている */
    var encodedAs by remember { mutableStateOf<Recording?>(null) }
    LaunchedEffect(Unit) {
        repo.events.filter { it == DenpaEvent.Opened || it == DenpaEvent.Changed("recordings") }.collectLatest {
            if (encodedAs != null) return@collectLatest
            delay(1_000)
            val (fresh, playback) = try {
                // 録画中・消した (404) なら移らない
                if (repo.api.recordingState(repo.base, recording.id)?.finished != true) return@collectLatest
                repo.refreshRecordings()
                // 録画の再生と同じ選び方で、エンコード済みのファイルを開けるかを見る
                repo.recordings.firstOrNull { it.id == recording.id } to
                    (repo.api.playback(repo.base, recording.id, playable) as? PlaybackLookup.Found)?.info
            } catch (_: Unauthorized) {
                return@collectLatest onUnauthorized()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // 一覧が読めない (denpa の入れ替えの最中)。次の通知で聞き直す
                return@collectLatest
            }
            if (Chase.handOff(fresh, playback)) encodedAs = fresh
        }
    }
    /*
     * 移るのは**観ている最中だけ** (止めている・操作バーや詳細を開いている・最後まで観た・離れる途中・裏に回っている間は待つ)。
     * 開いているものが急に消えたり、止めていたのに動き出したりしないように。閉じたら・動かしたら移る。
     *
     * **位置は denpa に直してもらう。** いまの位置は元の TS の時刻で、エンコード済み (CM を切ったもの・頭を捨てたもの) とは合わない。
     * `ts` として預けてから一覧を読み直し、エンコード済みの時刻になった `resumeMs` で開く。
     * 預けるのだけしくじっても、一覧の `resumeMs` は 15 秒おきに預けた位置を直したもの (少し戻るだけで、時刻は合う) なのでそれを使う。
     * 一覧が読めない・位置が無い (観終えて消えた) ときだけ、いまの位置のまま (時刻は合わないことがある)
     */
    LaunchedEffect(encodedAs, playing, bar, details, ended, deleted, ui.leaving, stoppedAt) {
        val fresh = encodedAs ?: return@LaunchedEffect
        if (!playing || bar != null || details || ended || deleted || ui.leaving || stoppedAt != null) return@LaunchedEffect
        val here = position()
        val moved = try {
            send(here, finished = false)
            repo.refreshRecordings()
            repo.recordings.firstOrNull { it.id == recording.id }?.resumeMs
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        onEncoded(fresh.copy(resumeMs = moved ?: here))
    }

    /**
     * 10 秒ずつ戻す・送る (左右とシークバー)。**位置を知らせるのは何も出していないときの左右だけ** — 操作バー (シークバー・止めている間の操作バー)
     * を出している間は、操作バーのタイトルとシークバーに位置が出ている
     */
    fun step(direction: Int) {
        val target = Chase.clamp(position() + direction * SEEK_STEP_MS, recorded())
        // もう最新 (か頭) で動けない。リクエストし直すと途切れるだけなので何もしない
        if (kotlin.math.abs(target - position()) < 1_000) return flash(if (direction > 0) "最新です" else "先頭です")
        pending = target
        at = target
        if (bar == null && playing) flash("${position(target)} / ${position(recorded())}")
    }
    /** `target` へ動く (外からのシーク)。左右と同じく録れたところに収め、すぐリクエストし直す。ほとんど動かないならリクエストしない */
    fun seekTo(target: Long) {
        val to = Chase.clamp(target, recorded())
        if (kotlin.math.abs(to - position()) < 1_000) return
        pending = null
        from = to
        attempt++
        at = to
        if (bar == null && playing) flash("${position(to)} / ${position(recorded())}")
    }
    fun toEdge() {
        pending = null
        from = Chase.clamp(recorded(), recorded())
        attempt++
        flash("最新へ")
    }
    /** 止める・動かす。止めたら操作の列を開いて「再生」にフォーカスし、動かしたら閉じて何も出さない (録画の再生と同じ) */
    fun togglePause() {
        if (player.playWhenReady) {
            player.playWhenReady = false
            pausedAt = System.nanoTime()
            at = position()
            length = recorded()
            flasher.clear()
            bar = Bar.Actions
        } else {
            // 長く止めていたら繋がりが切れているかもしれないので、止めた位置からリクエストし直す
            if (System.nanoTime() - pausedAt > LONG_PAUSE_NS) {
                from = position()
                attempt++
            }
            player.playWhenReady = true
            bar = null
        }
        playing = player.playWhenReady
    }
    /** 操作バーを開く。開く前の通知 (開いてすぐの番組名など) は消す (録画の再生と同じ) */
    fun open(which: Bar) {
        at = position()
        length = recorded()
        playing = player.playWhenReady
        flasher.clear()
        bar = which
    }
    val seekFocus = remember { FocusRequester() }
    // 外 (Google Home・音声など) からの操作も、リモコンと同じ関数で受ける。追っかけにはチャプターが無いので、前へ・次へは出さない
    MediaSessionFor(
        player,
        recording.title,
        recording.serviceName,
        position = { position() },
        duration = { recorded() },
        ended = ended,
        failed = error != null || refused,
        key = from to attempt,
        controls = SessionControls(
            play = { if (!ended && !player.playWhenReady) togglePause() },
            pause = { if (!ended && player.playWhenReady) togglePause() },
            seekTo = { to -> if (!ended) seekTo(to) },
            step = { direction -> if (!ended) step(direction) },
        ),
    )

    // 操作バー (終わり・止めている間・操作の列) を出している間は、通知を操作バーのタイトルに添える (録画の再生と同じ)
    val covered = ended || bar != null || !playing
    val shownError = when {
        quality == null && playable.empty -> NO_PLAYABLE_MESSAGE
        // 映る前に終わる・空の返事が続いた。追っかけでは局の空きではなく変換のことなので、追っかけの言い方で
        refused || error == EMPTY_STREAM_MESSAGE -> REFUSED
        error == null -> null
        notFound -> Chase.NOT_FOUND
        else -> withBusyAdvice(error, quality, repo.app.decoders)
    }
    PlayerFrame(player, overlay, shownError, active = bar == null && !details && !ended && !ui.leaving, captions = captions, jikkyo = jikkyo, recovery = recovery, covered = covered, above = {
        if (ended) {
            ControlBar(
                "最後まで観ました (録画は終わっています)",
                listOf("" to listOf(Control(BACK_TO_LIST, icon = R.drawable.ic_back, initial = true) { ui.leave() })),
            )
        } else if (bar == null && !playing) {
            // 止めている間の位置のバー (録画の再生と同じ)
            PausedBar(recording.title, "${position(at)} / ${position(length)} (録画済みのところまで)") { ProgressLine(at, length) }
        } else bar?.let { which ->
            LaunchedEffect(which) { if (which == Bar.SeekBar) runCatching { seekFocus.requestFocus() } }
            ControlBar(
                buildAnnotatedString {
                    append("録画中  ")
                    appendBroadcast(recording.title)
                    append("\n${position(at)} / ${position(length)} (録画済みのところまで)  ${codec.label}")
                },
                listOf(
                    "" to listOfNotNull(
                        playControl(playing) { togglePause() },
                        if (Chase.atEdge(at, length)) null else Control("最新", icon = R.drawable.ic_edge) { toEdge() },
                        speedControl(speed) { scope.stepSpeed(repo, speed) },
                    ),
                    // 選んだらすぐ入れて、いた位置からリクエストし直す (映るまでは前の映像のまま「… に切り替え中」)
                    "画質" to codec.controls(selection),
                    // 元の TS が流れているときは、音声は端末で選ぶ (`tracks`)。denpa にリクエストする音声のボタンは出さない
                    "" to tracks.controls(jikkyo.control(), jikkyo.listControl()) + baked.controls().takeIf { streamed != LiveQuality.Raw }.orEmpty(),
                ),
                header = { actions ->
                    // シークバーが操作バーのいちばん上の列。そこで上キーを押すと閉じて映像に戻る (録画と同じ)
                    ProgressLine(at, length, focus = seekFocus, down = actions, onUp = { bar = null }) { direction -> step(direction) }
                },
                focusActions = which == Bar.Actions,
                onActivity = { ui.touched = System.nanoTime() },
            )
        }
    }, onKey = { event ->
        when (recordingCommand(event.nativeKeyEvent.keyCode)) {
            RecordingCommand.Back -> { step(-1); true }
            RecordingCommand.Forward -> { step(1); true }
            RecordingCommand.SeekBar -> { open(Bar.SeekBar); true }
            RecordingCommand.Actions -> { open(Bar.Actions); true }
            RecordingCommand.PlayPause -> { togglePause(); true }
            RecordingCommand.NextSpeed -> { flash(scope.stepSpeed(repo, speed)); true }
            // 追っかけのストリームにはチャプターが無い
            RecordingCommand.NextChapter, RecordingCommand.PreviousChapter -> { flash("チャプターがありません"); true }
            RecordingCommand.Details -> { ui.details = true; true }
            null -> false
        }
    }, onCenter = { press -> ui.center(press) { togglePause() } })

    /** 消して一覧へ戻る (録画の再生と同じ。録っている間は denpa が断る)。消したら観た位置は預けない */
    fun deleteNow() = scope.deleteFromPlayer(repo, recording.id, flash, onUnauthorized) { deleted = true; ui.leave() }

    if (details) PlayerDetailDialog(repo, recording, onDelete = { deleteNow() }, onClose = { details = false }, onUnauthorized = onUnauthorized)
}

private const val REFUSED = "denpa が映像を送らずに閉じました (変換できなかったのかもしれません)。少し待つか、画質を替えてください"
