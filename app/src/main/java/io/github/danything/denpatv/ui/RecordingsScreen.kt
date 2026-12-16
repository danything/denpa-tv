package io.github.danything.denpatv.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.intl.LocaleList
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Card
import androidx.tv.material3.CardDefaults
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import io.github.danything.denpatv.data.DenpaEvent
import io.github.danything.denpatv.data.EpisodeCard
import io.github.danything.denpatv.data.GroupCard
import io.github.danything.denpatv.data.Images
import io.github.danything.denpatv.data.Recording
import io.github.danything.denpatv.data.RecordingGroups
import io.github.danything.denpatv.data.SeriesCard
import io.github.danything.denpatv.data.Unauthorized
import io.github.danything.denpatv.data.codecLabels
import io.github.danything.denpatv.data.durationLabel
import io.github.danything.denpatv.data.unwatched
import io.github.danything.denpatv.data.watched
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 録画の一覧。**数が多いので格子にして、番組 (シリーズ) ごとにまとめる** (denpa のホームの「まとめて表示」と同じ単位。並びは `RecordingGroups`)。
 * 2 本以上ある番組は 1 枚のカードで、決定で開くと中の回が放送順に並び、戻るキーで番組ごとの一覧へ戻る (その番組のカードにフォーカス)。
 * 開いた直後は、いちばん古い未視聴の回 (無ければ最新の回) にフォーカスする。
 *
 * 一覧を開くと一番下のカードにフォーカスする。長押しで詳細 (説明・再生・削除)。まとめたカードの長押しは何もしない。
 * 観て戻ってきたら、開いた録画にフォーカスし直す (閉じた番組の回なら、その番組のカード)
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun RecordingsScreen(
    repo: Repository,
    /** 観る。true なら続きではなく頭から (詳細の「最初から」) */
    onWatch: (Recording, Boolean) -> Unit,
    onUnauthorized: () -> Unit,
    /** ライブへ (録画が1つも無いときのボタン) */
    onLive: () -> Unit,
    /** 開いたときにカードにフォーカスするか (ライブから戻ったときは左のメニューがフォーカスを取るので false) */
    takeFocus: Boolean = true,
) {
    var recordings by remember { mutableStateOf(repo.recordings) }
    var error by remember { mutableStateOf<String?>(null) }
    var loaded by remember { mutableStateOf(recordings.isNotEmpty()) }
    var retry by remember { mutableIntStateOf(0) }
    /**
     * denpa の通知で読み直そうとして読めなかった (denpa が止まっている・入れ替わっている最中)。いまの一覧は出したまま、
     * 上の段の隅に「denpa に繋がっていません」と出しておく (古い一覧を観ていると分かるように)。次に読めたら消す
     */
    var offline by remember { mutableStateOf(false) }
    /** 下に数秒出す通知 (消せなかったときなど) */
    val (notice, notify) = rememberFlash()
    /** 詳しいところを開いている録画 (長押し) */
    var opened by remember { mutableStateOf<Recording?>(null) }
    /** 開いている番組のキー (画面を作り直しても残る)。1 本以下になったら閉じる (`RecordingGroups.open`) */
    var openGroup by rememberSaveable { mutableStateOf<String?>(null) }
    /** 画面に出すカードの並び。位置と隣はどれもここから引く */
    val groups by remember { derivedStateOf { RecordingGroups(recordings, openGroup) } }
    /**
     * 最後にフォーカスしていた録画 (まとめたカードなら最新の回)。観て戻ってきたらここにフォーカスし直す (画面を作り直しても残る)。
     * 閉じた番組の回なら、その番組のカードにフォーカスする
     */
    var lastFocused by rememberSaveable { mutableStateOf<Long?>(null) }
    /** いまカードにフォーカスがあれば、その録画 (まとめたカードなら最新の回。メニューや詳細にフォーカスがあるときは null) */
    var focusedCard by remember { mutableStateOf<Long?>(null) }
    val requesters = remember { mutableMapOf<Any, FocusRequester>() }
    val grid = rememberLazyGridState()
    val scope = rememberCoroutineScope()

    /** 開いている番組が 1 本以下になっていたら閉じる */
    fun closeIfGone() {
        if (openGroup != null && groups.open == null) openGroup = null
    }

    /**
     * その録画が入っているカードにフォーカスする (見えていなければ (一番下・消した隣) そこまで送ってから)。
     * 開いている番組に無い録画なら、番組を閉じてから
     */
    suspend fun focus(id: Long) {
        withFrameNanos { }
        if (groups.cardOf(id) == null && openGroup != null) {
            openGroup = null
            withFrameNanos { }
        }
        val card = groups.cardOf(id) ?: return
        if (requesters[card.key] == null || grid.layoutInfo.visibleItemsInfo.none { it.key == card.key }) groups.indexOf(id)?.let { grid.scrollToItem(it) }
        withFrameNanos { }
        runCatching { requesters[card.key]?.requestFocus() }
    }

    /**
     * 並びが `before` から変わった (読み直した・消した)。開いている番組が 1 本以下になったら閉じ、`had` にフォーカスしていたなら、
     * 残っていればその録画、消えていれば `before` での隣のカードにフォーカスし直す。
     * フォーカスし直すのは、カードが替わったとき (録り終えて番組にまとまった・1 本の番組が 2 本になったなど) と、番組を閉じたときだけ
     */
    suspend fun settle(before: RecordingGroups, had: Long?) {
        closeIfGone()
        val after = groups
        val next = had?.let { before.next(it, after) } ?: return
        if (next != had) lastFocused = next
        // まとめたカードの最新の回が消えても、上の段がそのカードを出し続けるように
        if (focusedCard == had) focusedCard = next
        if (after.cardOf(next)?.key != before.cardOf(had)?.key || before.open != after.open) focus(next)
    }

    suspend fun guarded(block: suspend () -> Unit) {
        try {
            block()
            error = null
            offline = false
        } catch (_: Unauthorized) {
            onUnauthorized()
        } catch (e: CancellationException) {
            // 画面を離れた。エラーにしない
            throw e
        } catch (e: Exception) {
            error = "denpa から録画の一覧を取得できません: ${e.message}"
        }
        recordings = repo.recordings
        loaded = true
    }

    /** 番組のカードを決定で開く (いちばん古い未視聴の回、無ければ最新の回にフォーカス) */
    fun openSeries(series: SeriesCard) {
        openGroup = series.group
        lastFocused = series.firstFocus.id
        scope.launch { focus(series.firstFocus.id) }
    }

    LaunchedEffect(retry) {
        // 戻ってきたときは読み直さない (並びが変わるとフォーカスし直す先がずれる)。観て戻ったとき (`positionSaved`)・追っかけで観て戻ったときだけ読み直す
        // (観た位置・未視聴の点が変わった、録り終えた・エンコードが終わったかもしれない)。フォーカスし直す先は id で探すので、並びが変わっても戻れる
        if (repo.recordings.isEmpty() || retry > 0 || repo.recordingsStale) {
            repo.recordingsStale = false
            val before = groups
            guarded { repo.refreshRecordings() }
            // 録り終えて番組にまとまった・1 本の番組が 2 本になったら、カードのキーが替わるので、その録画が入っているカードへ。
            // フォーカスの先は読み直したあとに取る。戻った先 (`watchedOnReturn` など) を入れ終えていて、読み直す間にリモコンで動かした位置も使える。
            // ライブから戻ったときは左のメニューのまま
            settle(before, focusedCard ?: lastFocused?.takeIf { takeFocus })
        }
    }
    // denpa の通知 (録画が増えた・エンコードが終わった・消えた、繋ぎ直した) で読み直す。続けて来たらまとめて1回 (1 秒待つ)。
    // 読めなくてもいまの一覧を出したまま (次の通知か、戻ったときに読み直す)
    LaunchedEffect(Unit) {
        repo.events.filter { it == DenpaEvent.Opened || it == DenpaEvent.Changed("recordings") }.collectLatest {
            delay(1_000)
            if (!loaded) return@collectLatest
            val before = groups
            // 詳細を開いていれば、その録画にフォーカスがあるものと見なす
            val had = focusedCard ?: opened?.id
            repo.recordingsStale = false
            try {
                repo.refreshRecordings()
            } catch (_: Unauthorized) {
                return@collectLatest onUnauthorized()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                repo.recordingsStale = true
                offline = true
                return@collectLatest
            }
            recordings = repo.recordings
            error = null
            offline = false
            // 詳細を開いていれば新しい中身に替える (録り終えた・エンコードが終わったなど)
            opened = opened?.let { old -> recordings.firstOrNull { it.id == old.id } ?: old }
            // フォーカスしていた録画が消えたら (ブラウザで消したなど)、詳細を閉じて残っている隣へ。
            // 録り終えて番組にまとまった・開いた番組が 1 本以下になって閉じたときは、その録画が入っているカードへ
            if (had != null && recordings.none { it.id == had } && opened?.id == had) opened = null
            settle(before, had)
        }
    }
    LaunchedEffect(loaded) {
        // 「続きを視聴」(テレビのホーム) から観て戻ってきたら、観た録画に (画面を作り直したので、前にフォーカスしていた録画は残っていない)
        repo.watchedOnReturn?.let { lastFocused = it; repo.watchedOnReturn = null }
        // 再生の画面で消して戻ってきたら、消す前の並びでその隣にフォーカスする (「続きを視聴」から観て消したときも)
        repo.focusOnReturn?.let { removed ->
            repo.focusOnReturn = null
            RecordingGroups(removed.before, openGroup).next(removed.id, groups)?.let { lastFocused = it }
        }
        // 離れている間に開いた番組が 1 本以下になっていたら閉じる
        closeIfGone()
        // 観て戻ったら開いた録画に。初めては一番下のカード: 古いものから片付けられるように (ブラウザの denpa と同じ)
        val id = lastFocused?.takeIf { id -> recordings.any { it.id == id } } ?: groups.cards.lastOrNull()?.recording?.id ?: return@LaunchedEffect
        if (takeFocus) focus(id)
    }

    if (!loaded) return Centered("読み込んでいます…")
    error?.let { message ->
        Column(
            Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(message, style = MaterialTheme.typography.titleMedium)
            // 古すぎる denpa なら、取れないのはたぶんそのせい
            repo.denpaWarning?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = Palette.Reserved) }
            DenpaButton(onClick = { retry++ }) { Text("再試行") }
        }
        return
    }
    if (recordings.isEmpty()) return NoRecordings(repo, onLive, takeFocus)

    /** カード1枚の大きさ (px)。隣の録画のポスターを先に読むときの大きさ。組むたびに書くだけで、画面は読まない */
    val cardSize = remember { IntArray(2) }
    /** カードの番組名の幅 (px)。どのカードも同じ幅なので、組んだものから分け合う (`EpisodeTitle`) */
    val titleWidth = remember { IntArray(1) }

    // 戻るキーで番組ごとの一覧へ戻り、開いていた番組のカードにフォーカスする
    BackHandler(enabled = groups.open != null) {
        val back = lastFocused?.takeIf { groups.cardOf(it) != null } ?: groups.cards.last().recording.id
        openGroup = null
        scope.launch { focus(back) }
    }

    val shelf = groups
    Box(Modifier.fillMaxSize().background(Palette.Background)) {
        /*
         * 上の段 (背景の画像と見出し) だけが、フォーカスしている録画を読む (`{ focusedCard ?: lastFocused }` を渡して中で読む)。
         * フォーカスが動いても組み直すのは上の段だけで、一覧 (この関数と格子) は組み直さない
         */
        HeroArea(repo, shelf, { focusedCard ?: lastFocused }, cardSize, offline, onUnauthorized)
        Column(Modifier.fillMaxSize()) {
            Spacer(Modifier.height(HERO_HEIGHT))
            Box(Modifier.fillMaxWidth().weight(1f)) {
                val density = LocalDensity.current
                val rowTop = remember(density) { RowTop(with(density) { GRID_TOP.toPx() }) }
                CompositionLocalProvider(LocalBringIntoViewSpec provides rowTop) {
                    LazyVerticalGrid(
                        columns = GridCells.Fixed(GRID_COLUMNS),
                        state = grid,
                        modifier = Modifier.fillMaxSize(),
                        // フォーカスしたカードは膨らんで光るので、上と横に切れないぶん空けておく
                        contentPadding = PaddingValues(start = EDGE, end = GRID_END, top = GRID_TOP, bottom = GRID_BOTTOM),
                        horizontalArrangement = Arrangement.spacedBy(GRID_GAP),
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        // 日ごとの見出しは挟まない (まとめたカードには古い回も入る)。日付はカードの 2 行目に出す
                        shelf.cards.forEach { card ->
                            item(key = card.key, contentType = if (card is SeriesCard) "series" else "recording") {
                                val requester = remember(card.key) { requesters.getOrPut(card.key) { FocusRequester() } }
                                val recording = card.recording
                                RecordingCard(
                                    repo,
                                    card,
                                    cardSize = cardSize,
                                    titleWidth = titleWidth,
                                    modifier = Modifier.focusRequester(requester).onFocusChanged {
                                        if (it.isFocused) {
                                            lastFocused = recording.id
                                            focusedCard = recording.id
                                        } else if (focusedCard in card.ids) {
                                            focusedCard = null
                                        }
                                    },
                                    onClick = { if (card is SeriesCard) openSeries(card) else onWatch(recording, false) },
                                    // まとめたカードの長押しは何もしない (詳細は録画 1 本のもの。開いた中の回で長押しする)
                                    onLongClick = { if (card is EpisodeCard) opened = recording },
                                )
                            }
                        }
                    }
                }
                // 送っている途中に上の端で切れるカードを、地の色へ溶かす
                Box(Modifier.fillMaxWidth().height(GRID_FADE_HEIGHT).background(GRID_FADE))
                // 下の端で切れる次の段 (ポスターと番組名の先頭) も溶かす。一覧の終わりの余白 (`GRID_BOTTOM`) より短く、最後の段には掛けない
                Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(GRID_BOTTOM_FADE_HEIGHT).background(GRID_BOTTOM_FADE))
            }
        }
        notice?.let { text ->
            Text(
                text.toString(),
                style = MaterialTheme.typography.bodyMedium,
                color = Palette.Text,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 32.dp)
                    .background(Palette.SurfaceRaised, RoundedCornerShape(8.dp))
                    .padding(horizontal = 20.dp, vertical = 10.dp),
            )
        }
    }

    opened?.let { recording ->
        RecordingDetailDialog(
            repo,
            recording,
            onPlay = { fromStart -> opened = null; onWatch(recording, fromStart) },
            onDelete = {
                opened = null
                scope.launch {
                    val before = groups
                    var deleted = false
                    guarded {
                        if (repo.api.deleteRecording(repo.base, recording.id)) {
                            // 読み直さず手元から抜く (続きまで読んだぶんを残す)
                            repo.forgetRecording(recording.id)
                            deleted = true
                        } else {
                            // 再生の画面と同じ通知
                            notify(NOT_DELETED)
                        }
                    }
                    // 消したら、消す前の並びで隣のカードへ (開いた番組が 1 本になったら閉じて、残った回のカードへ)
                    if (deleted) settle(before, recording.id) else lastFocused?.let { focus(it) }
                }
            },
            onDismiss = {
                opened = null
                runCatching { requesters[recording.id]?.requestFocus() }
            },
            onUnauthorized = onUnauthorized,
        )
    }
}

/**
 * 上の段: 背景の画像と見出し。`shownId` (フォーカスしているカードの録画、無ければ最後にフォーカスしていた録画) を**ここだけで**読む。
 *
 * - **背景の画像と説明は、フォーカスが止まってから替える** (`HERO_SETTLE_MS`)。続けて送っている間に、通り過ぎる録画の画像を読んで
 *   敷き直したり説明を取りに行ったりしない。番組名などの文字はすぐ替える
 * - 止まったら、前後のカード (`PREFETCH` 枚) のポスターを先に読んでおく (送った先のカードにすぐ画像が出る)
 * - まとめたカードは、番組名・本数と最新の回の画像を出す (説明は取らない。説明は録画 1 本のもの)
 */
@Composable
private fun HeroArea(repo: Repository, groups: RecordingGroups, shownId: () -> Long?, cardSize: IntArray, offline: Boolean, onUnauthorized: () -> Unit) {
    val shown = shownId()?.let(groups::cardOf) ?: groups.cards.last()
    var settled by remember { mutableStateOf(shown.key) }
    LaunchedEffect(shown.key) {
        if (settled != shown.key) delay(HERO_SETTLE_MS)
        settled = shown.key
    }
    /** 説明の冒頭の 1 行 (録画ごとに、取れるまで。説明の無い録画は空) */
    val descriptions = remember { mutableStateMapOf<Long, String>() }
    LaunchedEffect(settled) {
        val key = settled
        // 先読みは説明と並べて (先読みを待たずに説明を取りに行く)。止まる先が替わったら一緒にやめる
        launch {
            // 開いたばかりでカードがまだ測られていなければ、測られるまで待つ (少しだけ)
            repeat(CARD_SIZE_WAITS) { if (cardSize[0] <= 0) delay(CARD_SIZE_WAIT_MS) }
            prefetch(repo, groups.cards, key, cardSize[0], cardSize[1])
        }
        // 録画 1 本のカードだけ (キーが録画の id)
        val id = key as? Long ?: return@LaunchedEffect
        if (id in descriptions) return@LaunchedEffect
        val detail = try {
            repo.api.recordingDetail(repo.base, id)
        } catch (_: Unauthorized) {
            return@LaunchedEffect onUnauthorized()
        }
        // 取れなかったら覚えない (次にこの録画に止まったときに取り直す)
        detail?.let { descriptions[id] = it.description.lineSequence().firstOrNull { line -> line.isNotBlank() }?.trim().orEmpty() }
    }
    Box(Modifier.fillMaxWidth()) {
        val backdrop = groups.cards.firstOrNull { it.key == settled }?.recording
        Backdrop(repo.url(backdrop?.poster), repo.token, Modifier.align(Alignment.TopEnd).fillMaxWidth(BACKDROP_WIDTH).height(BACKDROP_HEIGHT))
        Hero(repo, shown, if (shown is EpisodeCard) descriptions[shown.recording.id].orEmpty() else "", offline)
    }
}

/**
 * 止まったカードの前後 `PREFETCH` 枚のポスター (まとめたカードは最新の回) を、カードの大きさで先に読む (覚えているものは読まない)。IO の上で。
 * 近いものから (止まってすぐ隣へ送られても間に合うように)
 */
private suspend fun prefetch(repo: Repository, cards: List<GroupCard>, key: Any, width: Int, height: Int) {
    if (width <= 0 || height <= 0) return
    val at = cards.indexOfFirst { it.key == key }.takeIf { it >= 0 } ?: return
    val near = nearFirst(at, PREFETCH, cards.size).map { cards[it].recording }
    withContext(Dispatchers.IO) {
        near.mapNotNull { repo.url(it.poster) }.forEach { url ->
            if (Images.cached(url, width, height, opaque = true) == null) Images.load(url, width, height, repo.token, opaque = true)
        }
    }
}

/**
 * 一覧の上の見出し (Google TV の「没入型の一覧」の上の段)。**フォーカスしている録画を大きく**: 番組名・局と放送日時と長さ・
 * ラベル (録画中・エンコード中・観た位置・形式)・説明の冒頭の 1 行。
 * まとめたカードは番組名・「N 本・未視聴 M 本」と最新の回の日時。
 * いちばん上の1行は画面の名前と手引き、denpa が古すぎるときの1行、新しいバージョンの通知 (一覧の頭の段から上キーでフォーカスが移る)。
 * 高さは決めておく (録画ごとに行の数が違っても、下の一覧が上下に動かないように)
 */
@Composable
private fun Hero(repo: Repository, card: GroupCard, description: String, offline: Boolean) {
    val recording = card.recording
    val series = card as? SeriesCard
    /** 番組名の幅 (フォーカスを動かしてタイトルが替わっても、前の幅で切っておく) */
    val titleWidth = remember { IntArray(1) }
    Column(
        Modifier.fillMaxWidth().height(HERO_HEIGHT).padding(start = EDGE, end = GRID_END, top = SAFE_VERTICAL),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Text("録画", style = MaterialTheme.typography.titleMedium, color = Palette.AccentBright)
            Text(if (series != null) SERIES_HINT else HERO_HINT, style = MaterialTheme.typography.bodySmall, color = Palette.TextMuted)
            if (offline) Badge("denpa に繋がっていません", Palette.Reserved, Palette.Background)
            // 繋いだ denpa が古すぎる (Repository.checkVersion)。新しいバージョンの通知を押し出さないよう、余りの幅で切る
            repo.denpaWarning?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.bodySmall,
                    color = Palette.Reserved,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
            }
            // 新しいバージョンがあれば (上キーでフォーカスが移る)
            UpdateNotice(repo.app.updater)
        }
        Spacer(Modifier.height(4.dp))
        // 1行に収まらなければ話数を残して途中を切る (カードと同じ)
        EpisodeTitle(
            series?.name ?: recording.title,
            MaterialTheme.typography.headlineMedium.merge(TITLE_TEXT),
            Palette.Text,
            maxLines = 1,
            width = titleWidth,
            modifier = Modifier.widthIn(max = HERO_TEXT_WIDTH),
            unwatched = series?.let { it.unwatchedCount > 0 } ?: recording.unwatched,
        )
        Text(
            (series?.let(::seriesMeta) ?: heroMeta(recording)).withBroadcastFont(),
            style = MaterialTheme.typography.titleSmall,
            color = Palette.TextMuted,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        // ラベルと観た割合は録画 1 本のものだけ
        if (series == null) Row(
            Modifier.padding(top = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (recording.recording) Badge(RECORDING_BADGE, Palette.Recording, Color.White)
            encodingOf(repo, recording.id)?.let { Badge("エンコード中 ${(it * 100).toInt()}%", Palette.Accent, Palette.OnAccent) }
            recording.watched?.let { part ->
                Box(Modifier.width(120.dp).height(4.dp).background(Color(0x55FFFFFF), RoundedCornerShape(2.dp))) {
                    Box(Modifier.fillMaxWidth(part).height(4.dp).background(Palette.AccentBright, RoundedCornerShape(2.dp)))
                }
                Text("${(part * 100).toInt()}% 観た", style = MaterialTheme.typography.labelMedium, color = Palette.Text)
            }
            if (!recording.recording) recording.codecLabels.forEach { Badge(it, Palette.SurfaceRaised.copy(alpha = 0.85f), Palette.Text) }
        }
        if (description.isNotEmpty()) {
            Text(
                description,
                style = MaterialTheme.typography.bodyMedium.broadcast(),
                color = Palette.TextMuted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = HERO_TEXT_WIDTH),
            )
        }
    }
}

/**
 * 上の段の手引き。カードの番組名の先頭の水色の点 (`EpisodeTitle` の `unwatched`) が何かも一言。
 * 長押しの手引きは録画 1 本のカードだけに出す (まとめたカードの長押しは何もしない。`SERIES_HINT`)
 */
private val HERO_HINT = hint("長押しで詳細 (説明・削除)   ")

/** まとめたカードにフォーカスしているときの手引き (効く操作だけ) */
private val SERIES_HINT = hint("")

private fun hint(action: String) = buildAnnotatedString {
    append(action)
    withStyle(SpanStyle(color = Palette.AccentBright)) { append("●") }
    append(" まだ観ていない")
}

/**
 * 録画が1つも無いとき。**ライブへのボタンを置く** (何も押せない画面にしない。左キーでメニューにも行ける)。
 * ライブから戻ったときは左のメニューがフォーカスを取るので、ボタンにはフォーカスしない (`takeFocus`)
 */
@Composable
private fun NoRecordings(repo: Repository, onLive: () -> Unit, takeFocus: Boolean) {
    val live = remember { FocusRequester() }
    LaunchedEffect(Unit) { if (takeFocus) runCatching { live.requestFocus() } }
    Column(
        Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("観られる録画はまだありません", style = MaterialTheme.typography.titleLarge)
        repo.denpaWarning?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = Palette.Reserved) }
        DenpaButton(onClick = onLive, modifier = Modifier.focusRequester(live)) { Text("ライブへ") }
    }
}

/**
 * 上の段の後ろに敷く、フォーカスしている録画の画像。**ぼかして暗くし、左と下を地の色へ溶かす** (上の文字が読めるように)。
 * ぼかしは読むときに済ませておく (`BlurredImage`。ごく小さく読んで引き伸ばす)。描くたびにぼかさないので軽く、どのバージョンでも同じ見た目。
 * 替えるときは2枚を透かし具合だけで入れ替える (Crossfade)
 */
@Composable
private fun Backdrop(url: String?, token: String?, modifier: Modifier) {
    Box(modifier) {
        Crossfade(url, animationSpec = tween(BACKDROP_FADE_MS), label = "backdrop") { shown ->
            if (shown != null) BlurredImage(shown, token, Modifier.fillMaxSize())
        }
        Box(Modifier.matchParentSize().background(BACKDROP_LEFT))
        Box(Modifier.matchParentSize().background(BACKDROP_BOTTOM))
    }
}

/**
 * その録画のエンコードの進み。**その録画の値が変わったときだけ組み直す** (`derivedStateOf`)。進みの表 (`Repository.encoding`)
 * をそのまま読むと、どれか1件の通知 (数秒ごと) で、見えているカードが全部組み直しになる
 */
@Composable
private fun encodingOf(repo: Repository, id: Long): Float? {
    val encoding by remember(repo, id) { derivedStateOf { repo.encoding[id] } }
    return encoding
}

/** 角の丸い小さなラベル (録画中・エンコード中・形式) */
@Composable
private fun Badge(label: String, background: Color, color: Color) {
    Text(
        label,
        style = MaterialTheme.typography.labelMedium,
        color = color,
        maxLines = 1,
        modifier = Modifier.background(background, TagShape).padding(horizontal = 8.dp, vertical = 2.dp),
    )
}

/**
 * 録画のカード。**画像を大きく** (16:9。Google TV の横長のカード。角 12dp) し、**番組名を画像の下の縁に重ねて2行まで、大きく太く**
 * (暗いグラデーションの上に白い字)。画像の下には局と放送の時刻を1行。長さ・形式・説明は上の段に出す。
 *
 * 画像は放送から切り出したもの (暗転・CM・字幕の無い場面のこともある) で、画像だけでは何の番組か分からないことがあるので、
 * **フォーカスしていないカードもタイトルで見分けられるように**する。タイトルを画像の下に置くと1段が高くなり、下の段は画像だけ見えてタイトルが切れる
 * (いちばん見たいものが見えない) ので、画像に重ねる。収まらないタイトルは話数を残して途中を切る (`EpisodeTitle`)。
 *
 * 画像の上に、録っている最中なら「● 録画中」、エンコード中なら進み、下の縁に観た割合のバー。まだ観ていないものは番組名の先頭に点 (`unwatched`)。
 * まとめたカード (`SeriesCard`) は最新の回の画像に番組名を重ね、下に「N 本・未視聴 M 本」と最新の回の日時。未視聴の回があれば番組名の先頭に点。
 * フォーカスすると膨らみ、azure の縁と光 (`Focus`)
 */
@Composable
private fun RecordingCard(
    repo: Repository,
    card: GroupCard,
    /** 画像の大きさ (px) を書いておく所 (先読みを、画像と同じ大きさ = 同じキャッシュのキーで読むため) */
    cardSize: IntArray,
    /** 番組名の幅を分け合う所 (`EpisodeTitle`) */
    titleWidth: IntArray,
    modifier: Modifier,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    val recording = card.recording
    val series = card as? SeriesCard
    val shape = CardShape
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        // 決定の長押しは繰り返しが来なくても押した長さで決める (`centerPresses`)。カードの onClick・onLongClick は手で触れたとき・読み上げ用
        Card(
            onClick = onClick,
            onLongClick = onLongClick,
            modifier = modifier.centerPresses(onClick, onLongClick).fillMaxWidth().aspectRatio(16f / 9f),
            shape = CardDefaults.shape(shape),
            colors = CardDefaults.colors(containerColor = Palette.Surface, focusedContainerColor = Palette.Surface),
            scale = CardDefaults.scale(focusedScale = Focus.CARD_SCALE),
            border = CardDefaults.border(focusedBorder = Focus.border(shape)),
            glow = CardDefaults.glow(focusedGlow = Focus.glow),
        ) {
            Box(
                Modifier.fillMaxSize().onSizeChanged {
                    cardSize[0] = it.width
                    cardSize[1] = it.height
                },
            ) {
                RemoteImage(repo.url(recording.poster), ContentScale.Crop, Modifier.fillMaxSize(), repo.token, opaque = true)
                // ラベルと観た割合は録画 1 本のものだけ
                if (series == null) Column(Modifier.align(Alignment.TopStart).padding(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (recording.recording) Badge(RECORDING_BADGE, Palette.Recording, Color.White)
                    // エンコードしている間は進み (denpa の通知で動く)
                    encodingOf(repo, recording.id)?.let { Badge("エンコード中 ${(it * 100).toInt()}%", Palette.Background.copy(alpha = 0.85f), Palette.Text) }
                }
                // 番組名は下の縁に。上は暗いグラデーションへ溶かす (明るい画像・字の入った画像でも読めるように)
                Box(
                    Modifier
                        .align(Alignment.BottomStart)
                        .fillMaxWidth()
                        .background(TITLE_SCRIM)
                        .padding(start = CARD_TITLE_PADDING, end = CARD_TITLE_PADDING, top = 24.dp, bottom = CARD_TITLE_PADDING),
                ) {
                    EpisodeTitle(
                        series?.name ?: recording.title,
                        CARD_TITLE,
                        Color.White,
                        maxLines = 2,
                        width = titleWidth,
                        unwatched = series?.let { it.unwatchedCount > 0 } ?: recording.unwatched,
                    )
                }
                // 観た割合 (続きの位置があるときだけ)。画像の下の縁に
                if (series == null) recording.watched?.let { part ->
                    Box(Modifier.align(Alignment.BottomStart).fillMaxWidth().height(5.dp).background(Color(0x99000000))) {
                        Box(Modifier.fillMaxWidth(part).height(5.dp).background(Palette.AccentBright))
                    }
                }
            }
        }
        Text(
            (series?.let(::seriesMeta) ?: cardMeta(recording)).withBroadcastFont(),
            style = MaterialTheme.typography.labelLarge,
            color = Palette.TextMuted,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * 番組名の折り方: 文節で折り (日本語として組む。端末の言語が英語でも)、行頭に「っ」「ー」などを置かない。
 * `WordBreak.Phrase` は Android 13 から (それより前は字ごとに折る)
 */
private val TITLE_TEXT = TextStyle(
    lineBreak = LineBreak(LineBreak.Strategy.Balanced, LineBreak.Strictness.Strict, LineBreak.WordBreak.Phrase),
    localeList = LocaleList("ja-JP"),
)

/**
 * 格子の列の数。**3 列にしてカードを大きく** (幅 260dp ほど)。4 列 (180dp ほど) では番組名が2行に 9 字ほどしか入らず、
 * 長いタイトルはほとんど切れていた。左のメニューを細くした幅もカードに回す
 */
private const val GRID_COLUMNS = 3

/** カードの番組名 (カードの幅に合わせた大きさ。2行に 12 字ほど入り、離れても読める大きさと太さ) と、グラデーションの中の余白 */
private val CARD_TITLE = TITLE_TEXT.copy(
    fontSize = 20.sp,
    lineHeight = 27.sp,
    fontWeight = FontWeight.SemiBold,
)
private val CARD_TITLE_PADDING = 12.dp

/** 番組名の下に敷くグラデーション (上は透かし、字のあたりは濃く) */
private val TITLE_SCRIM = Brush.verticalGradient(0f to Color.Transparent, 0.3f to Color(0xC0000000), 1f to Color(0xF0000000))

/** カードの2行目: 局と放送日時 (日ごとの見出しは無い)。局名は放送の字 */
private fun cardMeta(recording: Recording): AnnotatedString = metaLine(recording, WHEN.format(Date(recording.startAt)))

/** まとめたカードと上の段の2行目: 「3 本・未視聴 2 本」と最新の回の放送日時 */
private fun seriesMeta(series: SeriesCard): AnnotatedString =
    AnnotatedString(series.countLabel + "  ・  " + WHEN.format(Date(series.recording.startAt)))

/** 上の段の局と放送日時と長さ。局名は放送の字 */
private fun heroMeta(recording: Recording): AnnotatedString =
    metaLine(recording, WHEN.format(Date(recording.startAt)), recording.durationMs?.let(::durationLabel))

/**
 * 局と、後ろに続くものを「・」で繋ぐ。局名に印を付ける (`broadcastPrefix`)。**局名は放送のまま** (全角の英数字も半角に寄せない。
 * 放送の字 (Denpa Font) が詰めて組む。全角の空白は詰める字に入らないので広めに空くが、放送の字なので変えない)
 */
private fun metaLine(recording: Recording, vararg rest: String?): AnnotatedString {
    val service = recording.serviceName
    return broadcastPrefix((listOf(service) + rest).filterNotNull().joinToString("  ・  "), service)
}

internal const val RECORDING_BADGE = "● 録画中"

/** カードと上の段の放送日時 */
private val WHEN = SimpleDateFormat("M/d(E) HH:mm", Locale.JAPAN)

/** 一覧の左の端 (上の段の文字と揃える) */
private val EDGE = 32.dp

/** 上の段の高さと、文字の幅 (1行を長くしすぎない) */
private val HERO_HEIGHT = 196.dp
private val HERO_TEXT_WIDTH = 640.dp

/** 背景の画像を替えるまでフォーカスが止まっている間 (ミリ秒) と、入れ替えの長さ */
private const val HERO_SETTLE_MS = 450L
private const val BACKDROP_FADE_MS = 250

/** 止まった録画の前後で、先にポスターを読む件数 (前後2段ぶん) */
private const val PREFETCH = GRID_COLUMNS * 2

/** 先読みの前に、カードが測られるのを待つ回数と間 (ミリ秒) */
private const val CARD_SIZE_WAITS = 20
private const val CARD_SIZE_WAIT_MS = 50L

/** `at` の前後 `count` 件の位置を、近い順に (`at`, `at+1`, `at-1`, `at+2`, …)。端は飛ばす */
internal fun nearFirst(at: Int, count: Int, size: Int): List<Int> = buildList {
    if (at in 0 until size) add(at)
    for (d in 1..count) {
        if (at + d < size) add(at + d)
        if (at - d >= 0) add(at - d)
    }
}

/** 背景の画像の大きさ (画面の幅・高さに対して) */
private const val BACKDROP_WIDTH = 0.72f
private val BACKDROP_HEIGHT = HERO_HEIGHT + 32.dp

/** 背景の画像を、左は地の色へ溶かし、右も暗くする */
private val BACKDROP_LEFT = Brush.horizontalGradient(
    0f to Palette.Background,
    0.4f to Palette.Background.copy(alpha = 0.78f),
    1f to Palette.Background.copy(alpha = 0.45f),
)
private val BACKDROP_BOTTOM = Brush.verticalGradient(0.35f to Color.Transparent, 0.85f to Palette.Background)

/** 格子の上の余白 (フォーカスした段のカードが膨らんで光るぶん)、右の余白、カードの間 */
private val GRID_TOP = 14.dp
private val GRID_END = SAFE_HORIZONTAL
private val GRID_GAP = 24.dp

/**
 * 格子の上の端の溶かし。上半分は塗りつぶす (上に隠れたカードの字の裾が覗かないように)。
 * 上の余白 (`GRID_TOP`) より短くし、上の端に揃えた段の膨らんだカードの縁には掛けない
 */
private val GRID_FADE_HEIGHT = 9.dp

private val GRID_FADE = Brush.verticalGradient(0f to Palette.Background, 0.5f to Palette.Background, 1f to Color.Transparent)

/** 一覧の終わりの余白と、下の端の溶かし (3 列ではカードが大きく、次の段は番組名の途中で切れるので) */
private val GRID_BOTTOM = 48.dp
private val GRID_BOTTOM_FADE_HEIGHT = 40.dp
private val GRID_BOTTOM_FADE = Brush.verticalGradient(0f to Color.Transparent, 1f to Palette.Background)

/**
 * **フォーカスしたカードの段を、格子の上の端に揃える** (Google TV の一覧と同じく、目の置き場を変えない)。
 * テレビの既定 (フォーカスしたものを枠の 3 割の高さへ) では、上の段の番組名だけが画像から切れて覗いていた。
 * 一覧の終わりはそれ以上送らない (下に余白を足さない) ので、一番下 (開いたときにフォーカスするカード) では
 * その上の段も見えている
 */
@OptIn(ExperimentalFoundationApi::class)
private class RowTop(private val top: Float) : BringIntoViewSpec {
    override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float = offset - top
}
