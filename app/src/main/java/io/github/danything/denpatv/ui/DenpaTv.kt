package io.github.danything.denpatv.ui

import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.navigation3.ui.NavDisplay
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import io.github.danything.denpatv.DenpaApp
import io.github.danything.denpatv.data.BaseUrl
import io.github.danything.denpatv.data.chasing
import io.github.danything.denpatv.data.Connection
import io.github.danything.denpatv.data.DeepLink
import io.github.danything.denpatv.data.DenpaEvent
import io.github.danything.denpatv.data.EewBack
import io.github.danything.denpatv.data.EewTone
import io.github.danything.denpatv.data.Unauthorized
import io.github.danything.denpatv.data.Service
import io.github.danything.denpatv.data.findService
import io.github.danything.denpatv.data.linkStartFits
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable

/**
 * 画面の行き先。Navigation 3 は戻る履歴をただのリストとして持つ。
 * `link` はリンク (`denpa://…`) と緊急地震速報で開くたびに変える。同じ行き先でも画面を作り直す (別の局を映す・録画の一覧に戻す)
 */
@Serializable data class Main(val link: Long = 0) : NavKey
@Serializable data class Live(val link: Long = 0) : NavKey
/**
 * 録画を観る。`fromStart` なら続きではなく頭から (詳細の「最初から」)。`startMs` があればそこから (緊急地震速報の「元に戻す」と、リンクの `?t=`)。
 * `link` はリンクで開くたびに変える。同じ録画を観ている途中に来ても画面を作り直し、その位置から開く
 */
@Serializable data class Watch(val recordingId: Long, val fromStart: Boolean = false, val startMs: Long? = null, val link: Long = 0) : NavKey
/** 設定の「ライセンス」と、その全文 (`index` は licenses.json の components の何番目か) */
@Serializable data object LicenseList : NavKey
@Serializable data class LicenseText(val index: Int) : NavKey

@Composable
fun DenpaTv(app: DenpaApp, link: MutableState<DeepLink?>) {
    DenpaTheme(app.denpaFont.fonts) {
        val back = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
        Surface(modifier = Modifier.fillMaxSize().backKeyGoesBack(back)) {
            // 未設定 (null) と読み込み中を分ける。読み込み中は何も出さない
            val connection by app.settings.connection.collectAsState(initial = LOADING)
            val saved = connection
            val base = saved?.let { BaseUrl.normalize(it.server) }
            when {
                saved === LOADING -> Box(Modifier.fillMaxSize())
                saved == null || base == null -> {
                    // まだ繋いでいない。リンクは捨てて、繋ぐ画面のまま
                    val context = LocalContext.current
                    LaunchedEffect(link.value) {
                        if (link.value == null) return@LaunchedEffect
                        link.value = null
                        notice(context, "先に denpa に繋いでください")
                    }
                    SetupScreen(app)
                }
                // 繋ぐ先が変わったら画面の履歴ごと作り直す
                else -> key(saved) { Navigation(app, base, saved.token, link) }
            }
        }
    }
}

@Composable
private fun Navigation(app: DenpaApp, base: java.net.URI, token: String?, link: MutableState<DeepLink?>) {
    val backStack = rememberNavBackStack(Main())
    val scope = rememberCoroutineScope()
    val repo = remember(base, token) { Repository(app, base, token) }
    /** アクセストークンが効かなくなった (外された・期限切れ)、または家の外と見なされた。忘れて繋ぐ画面へ */
    val unauthorized: () -> Unit = { scope.launch { app.settings.disconnect() } }
    // denpa の通知 (SSE) は、アプリが前に出ている間だけ1本繋ぐ。ここはどの画面より外なので Activity のライフサイクルに沿う
    LifecycleStartEffect(repo) {
        val job = scope.launch { repo.listen(unauthorized) }
        onStopOrDispose { job.cancel() }
    }
    // リンクで来たら開く。続けて来たら前のは捨てる (局や録画を探している途中でも)
    val context = LocalContext.current
    var opening by remember { mutableStateOf<Job?>(null) }
    LaunchedEffect(link.value) {
        val next = link.value ?: return@LaunchedEffect
        link.value = null
        opening?.cancel()
        opening = scope.launch { open(next, repo, backStack, unauthorized) { notice(context, it) } }
    }
    EewHandling(repo, backStack)
    NavDisplay(
        backStack = backStack,
        onBack = { if (backStack.size > 1) backStack.removeAt(backStack.lastIndex) },
        entryProvider = entryProvider {
            entry<Main> {
                MainScreen(
                    repo = repo,
                    onLive = { backStack.add(Live()) },
                    onWatch = { recording, fromStart -> backStack.add(Watch(recording.id, fromStart)) },
                    onUnauthorized = unauthorized,
                    onLicenses = { backStack.add(LicenseList) },
                )
            }
            entry<LicenseList> { LicensesScreen(onOpen = { backStack.add(LicenseText(it)) }) }
            entry<LicenseText> { key -> LicenseTextScreen(key.index) }
            entry<Live> { LivePlayerScreen(repo, onLeave = { backStack.removeAt(backStack.lastIndex) }, onUnauthorized = unauthorized) }
            entry<Watch> { key ->
                val leave = { backStack.removeAt(backStack.lastIndex); Unit }
                // 録画中は追っかけ (伸びている元の TS を denpa に流してもらう)、録り終えたものはファイルで
                // 「最初から」は続きの位置を持たないものとして開く (頭から流し、観た位置はいつもどおり預ける)
                // 追っかけの途中でエンコードが終わったら、読み直した録画 (続きはそこまで観た位置) に替えてファイルで続ける
                val opened = remember(key) {
                    mutableStateOf(
                        repo.recordings.firstOrNull { it.id == key.recordingId }?.let {
                            when {
                                key.startMs != null -> it.copy(resumeMs = key.startMs)
                                key.fromStart -> it.copy(resumeMs = null)
                                else -> it
                            }
                        },
                    )
                }
                val recording = opened.value
                /** リンクで位置を指定して開いた (観はじめの通知で「続きから」と言わない) */
                val linked = key.link != 0L && key.startMs != null
                when {
                    recording == null -> Centered("録画が見つかりません")
                    recording.chasing -> ChasePlayerScreen(repo, recording, leave, unauthorized, linked) { encoded ->
                        notice(context, "エンコードが終わったので、ファイルで再生します")
                        opened.value = encoded
                    }
                    else -> RecordingPlayerScreen(repo, recording, leave, unauthorized, linked)
                }
            }
        },
    )
}

/**
 * **緊急地震速報** (denpa の通知 `eew`。denpa の docs/player.md「緊急地震速報」)。どの画面にいても受けて文を出し (`EewDialog`)、
 * 初めての警報なら音を鳴らす (`EewTone`。プレイヤーと別に鳴らすので、鳴らし始めてすぐ切り替える)。
 * 切り替えるのは、アプリが前に出ていて、ライブ・追っかけ・録画を再生しているときだけ (`EewAlerts.receive`)。
 * ライブの画面はその場で局を替え、追っかけ・録画はライブへ移る (観た位置は画面を閉じるときに預ける)。取消では戻さない。
 * 「元に戻す」は前の局か、録画の観ていた位置へ戻る
 */
@Composable
private fun EewHandling(repo: Repository, backStack: NavBackStack<NavKey>) {
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    /** ライブを開き直す (最後に観ていた局を替えてから。戻るでメニューの画面へ。リンクの `denpa://live/<局>` と同じ) */
    fun openLive(serviceId: Long) {
        scope.launch {
            repo.app.settings.setLastService(serviceId)
            // 手元の局の一覧に無ければ、開いたライブに一覧を取り直してもらう (取り直さないと一覧の先頭の局を映す)
            if (repo.services.none { it.id == serviceId }) repo.servicesStale = true
            backStack.subList(1, backStack.size).clear()
            backStack.add(Live(System.nanoTime()))
        }
    }
    LaunchedEffect(repo) {
        repo.events.filterIsInstance<DenpaEvent.Eew>().collect { event ->
            // 通知はアプリが前に出ている間だけ繋いでいるが、裏に回る間際に届いたものでは切り替えない
            val foreground = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
            val result = repo.eew.receive(event.notice, foreground)
            if (result.sound && foreground) EewTone.play(repo.app.scope)
            val target = result.tune ?: return@collect
            // ライブの画面はその場で替える。追っかけ・録画と、ライブの画面の一覧に無い局は、ライブを開き直す
            if (repo.eew.screen?.select(target) != true) openLive(target)
        }
    }
    EewDialog(repo.eew) {
        when (val back = repo.eew.undo()) {
            null -> {}
            is EewBack.Live -> if (repo.eew.screen?.select(back.serviceId) != true) openLive(back.serviceId)
            is EewBack.Watch -> {
                backStack.subList(1, backStack.size).clear()
                backStack.add(Watch(back.recordingId, startMs = back.positionMs))
            }
        }
    }
}

/**
 * リンクの行き先を開く。**いまの再生の画面は置き換え、積み増さない。** 戻るで行く先は、ライブならメニュー、録画なら録画の一覧。
 * 観ている録画と同じ録画のリンクでも画面を作り直す (`Watch.link`) ので、`?t=` を付ければその位置へ飛ぶのと同じになる。
 * 番組表はメニューの画面の番組表 (`Repository.guideReturn` に局を置く)。
 * 局・録画が見つからなければ、ライブ・一覧をふつうに開いて1行知らせる
 */
private suspend fun open(
    link: DeepLink,
    repo: Repository,
    backStack: NavBackStack<NavKey>,
    unauthorized: () -> Unit,
    notice: (String) -> Unit,
) {
    val stamp = System.nanoTime()
    try {
        when (link) {
            is DeepLink.Live -> {
                // ライブは最後に観ていた局から映す。そこを替えて開く
                link.channel?.let { linkService(repo, it, notice) }?.let { repo.app.settings.setLastService(it.id) }
                backStack.subList(1, backStack.size).clear()
                backStack.add(Live(stamp))
            }
            is DeepLink.Guide -> {
                // その局 (無い・見つからなければ最後に観ていた局) のいまの番組にフォーカスして開く。最後に観ていた局は替えない
                val service = link.channel?.let { linkService(repo, it, notice) } ?: run {
                    if (repo.services.isEmpty()) refreshQuietly { repo.refreshServices() }
                    val last = repo.app.settings.lastService.first()
                    repo.services.firstOrNull { it.id == last }
                }
                repo.guideReturn = GuidePlace(service?.type ?: "GR", service?.id, null, System.currentTimeMillis())
                backStack.replaceAll(Main(stamp))
            }
            DeepLink.Recordings -> backStack.replaceAll(Main(stamp))
            is DeepLink.Watch -> {
                val id = link.id.toLongOrNull()
                val fetched = if (id != null && repo.recordings.none { it.id == id }) refreshQuietly { repo.refreshRecordings() } else true
                val recording = id?.let { repo.recordings.firstOrNull { it.id == id } }
                if (recording != null) {
                    // 位置が録画の長さ (録画中は録れた長さ) を超えていたら、いつもどおり続きから開く
                    val start = link.startMs?.takeIf { linkStartFits(recording, it, System.currentTimeMillis()) }
                    if (link.startMs != null && start == null) notice("${position(link.startMs)} は録画の長さを超えているため、続きから開きます")
                    // 一覧は作り直すので、戻ったときのフォーカスの先を預けておく
                    repo.watchedOnReturn = recording.id
                    backStack.replaceAll(Main(stamp), Watch(recording.id, startMs = start, link = stamp))
                } else {
                    notice(if (fetched) "録画 ${link.id.take(NOTICE_MAX)} が見つかりませんでした" else "録画の一覧を取得できませんでした")
                    backStack.replaceAll(Main(stamp))
                }
            }
        }
    } catch (_: Unauthorized) {
        unauthorized()
    }
}

/** リンクの局を探す (局の一覧が無い・古ければ取り直してから)。見つからなければ1行知らせて null */
private suspend fun linkService(repo: Repository, channel: String, notice: (String) -> Unit): Service? {
    val fetched = if (repo.services.isEmpty() || repo.servicesStale) refreshQuietly { repo.refreshServices() } else true
    val service = findService(repo.services, channel)
    when {
        service != null -> {}
        // 取れなかったのに「見つからない」とは言わない
        repo.services.isEmpty() && !fetched -> notice("局の一覧を取得できませんでした")
        else -> notice("${channel.take(NOTICE_MAX)} という局が見つかりませんでした")
    }
    return service
}

/** 取り直す。取れなくても続ける (手元の一覧で探す) — 取れたかを返す。401 と取り消し (次のリンクが来た) は上へ */
private suspend fun refreshQuietly(block: suspend () -> Unit): Boolean =
    try {
        block()
        true
    } catch (e: Unauthorized) {
        throw e
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        false
    }

/** 通知に入れるリンクの文字の長さ (ほかのアプリから長いものを投げられても1行に収める) */
private const val NOTICE_MAX = 40

private fun NavBackStack<NavKey>.replaceAll(vararg keys: NavKey) {
    // 先に足してから消す (空になる瞬間を作らない)
    val old = size
    addAll(keys)
    subList(0, old).clear()
}

/** 1行の通知 (リンクの局が見つからないなど)。画面をまたいでも出るよう Toast で */
private fun notice(context: Context, text: String) = Toast.makeText(context, text, Toast.LENGTH_LONG).show()

@Composable
fun Centered(text: String) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Text(text, style = MaterialTheme.typography.titleLarge)
    }
}

/**
 * **戻るキーは、フォーカスの移動に使わせず、そのまま「戻る」にする** (`BackHandler` が受ける)。
 *
 * Android 12 以前 (予測型の戻るが無い) では、戻るキーはまず画面の部品に届き、Compose はフォーカスのあるところから
 * **フォーカスを外へ出す** (FocusDirection.Exit) のに使ってしまう。そうなると、ライブのメニューや操作バーを開いて戻るを押しても
 * 操作バーは閉じず、フォーカスだけが操作バーの外へ抜けて (どこにもフォーカスが無いまま) リモコンが効かなくなったり、操作バーを飛ばして画面ごと戻ったりした。
 * Android 13 以降の予測型の戻るでは、もともと戻るキーは部品に届かない。どちらでも同じ動きにする。
 * 押し続けた繰り返しは捨て、離したときに1回だけ戻る
 */
private fun Modifier.backKeyGoesBack(dispatcher: OnBackPressedDispatcher?): Modifier = onPreviewKeyEvent { event ->
    if (event.key != Key.Back || dispatcher == null) return@onPreviewKeyEvent false
    if (event.type == KeyEventType.KeyUp && !event.nativeKeyEvent.isCanceled) dispatcher.onBackPressed()
    true
}

/** DataStore を読み終えるまでの印 */
private val LOADING = Connection("\u0000loading", null)
