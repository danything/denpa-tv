package io.github.danything.denpatv.ui

import android.view.WindowManager
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import io.github.danything.denpatv.data.EEW_CANCELLED
import io.github.danything.denpatv.data.EEW_CLOSE
import io.github.danything.denpatv.data.EEW_TITLE
import io.github.danything.denpatv.data.EEW_UNDO
import io.github.danything.denpatv.data.EewBack
import io.github.danything.denpatv.data.EewHeld
import io.github.danything.denpatv.data.EewNotice
import io.github.danything.denpatv.data.EewScene
import io.github.danything.denpatv.data.EewState
import io.github.danything.denpatv.data.EewStep
import io.github.danything.denpatv.data.closeEew
import io.github.danything.denpatv.data.eewAnnounced
import io.github.danything.denpatv.data.eewReasonLine
import io.github.danything.denpatv.data.eewStep
import io.github.danything.denpatv.data.settleEew
import io.github.danything.denpatv.data.shownEew
import io.github.danything.denpatv.data.undoableEew
import kotlinx.coroutines.delay

/**
 * 再生している画面 (ライブ・追っかけ・録画) が、緊急地震速報のために見せるもの (`EewTarget` で置く)。
 * 置いていない画面 (メニュー・番組表・設定) では文だけを出し、切り替えない
 */
interface EewScreen {
    /** ライブでいま観ている局 (`services.id`)。追っかけ・録画では null */
    fun watching(): Long?

    /** 切り替える前に観ていたもの (「元に戻す」で戻る先) */
    fun here(): EewBack?

    /** ライブの画面で局を替える。替えられなければ false (追っかけ・録画、局の一覧に無い局) */
    fun select(serviceId: Long): Boolean = false
}

/**
 * **緊急地震速報の文と状態を、画面の外に持つ** (決め方は `eewStep`)。繋いでいる間ずっとあるので (`Repository`)、
 * 録画からライブへ移っても、裏に回って戻っても消えない。受けて切り替えるのは DenpaTv.kt の `EewHandling`
 */
class EewAlerts {
    var alerts by mutableStateOf<Map<String, EewHeld>>(emptyMap())
        private set

    /** 自動で消す時刻を跨ぐための時計 (出している間だけ進める。`EewDialog`) */
    var now by mutableLongStateOf(System.currentTimeMillis())
        private set

    /** いま再生している画面 (`EewTarget`)。無ければ切り替えない */
    var screen: EewScreen? = null

    /** 出している文 (閉じていない・10 分たっていない)。受けた順 */
    val shown: List<Pair<String, EewHeld>> get() = shownEew(alerts, now)

    /** 「元に戻す」を出すか */
    val undoable: Boolean get() = undoableEew(alerts, now) != null

    /**
     * 通知を受けて持つ。鳴らすか・切り替える先を返す。`foreground` はアプリが前に出ているか (裏のアプリは起こさない)。
     * 切り替えるなら、戻る先はいまの画面から取っておく
     */
    fun receive(notice: EewNotice, foreground: Boolean): EewStep {
        val at = System.currentTimeMillis()
        now = at
        val current = screen
        val result = eewStep(alerts, notice, EewScene(at, canTune = foreground && current != null, watching = current?.watching()))
        val tuned = result.tune?.let { result.alerts.getValue(notice.tag).copy(back = current?.here()) }
        alerts = if (tuned == null) result.alerts else result.alerts + (notice.tag to tuned)
        return result
    }

    /** 「警報を閉じる」。出している文を全部しまう。閉じた `tag` ではもう切り替えない */
    fun close() {
        // 時計は 15 秒おきにしか進めないので、押したときの時刻で決める (10 分を過ぎたばかりの文を閉じ漏らさない)
        tick()
        alerts = closeEew(alerts, now)
    }

    /** 「元に戻す」。戻る先を返し、この `tag` ではもう切り替えない (文は出したまま) */
    fun undo(): EewBack? {
        tick()
        val tag = undoableEew(alerts, now) ?: return null
        val back = alerts[tag]?.back
        alerts = settleEew(alerts, tag)
        return back
    }

    fun tick() {
        now = System.currentTimeMillis()
    }
}

/** 再生している画面が、緊急地震速報に見せるものを置く (画面を離れたら外す) */
@Composable
fun EewTarget(alerts: EewAlerts, watching: () -> Long?, here: () -> EewBack?, select: (Long) -> Boolean = { false }) {
    val currentWatching by rememberUpdatedState(watching)
    val currentHere by rememberUpdatedState(here)
    val currentSelect by rememberUpdatedState(select)
    DisposableEffect(alerts) {
        val screen = object : EewScreen {
            override fun watching() = currentWatching()
            override fun here() = currentHere()
            override fun select(serviceId: Long) = currentSelect(serviceId)
        }
        alerts.screen = screen
        onDispose { if (alerts.screen === screen) alerts.screen = null }
    }
}

/**
 * **緊急地震速報の文。** どの画面の上にも出す (テレビの前の人は sonae を開いていないことが多いので、番組表や設定でも)。
 * 別の窓 (Dialog) にして、**フォーカスを「警報を閉じる」に置く** (決定を 1 回押しただけで前の局へ戻らないように)。
 * 戻るも「警報を閉じる」と同じ。窓は透かして (暗くせずに) 映像を見せる。
 *
 * - 見出しは決まった文。取り消されたら「緊急地震速報は取り消されました」だけにする
 * - sonae の文 (`body`) は文字として出す
 * - 繋がったときに送り直された文 (`replay`) には、発表の時刻を添える
 * - 切り替えなかった理由 (`no-service`・`stale`) を 1 行添える
 * - 「元に戻す」は、警報で切り替えたときだけ出す
 */
@Composable
fun EewDialog(alerts: EewAlerts, onUndo: () -> Unit) {
    val shown = alerts.shown
    // 出している間だけ時計を進め、10 分たったものを消す
    LaunchedEffect(shown.isNotEmpty()) {
        alerts.tick()
        while (alerts.shown.isNotEmpty()) {
            delay(TICK_MS)
            alerts.tick()
        }
    }
    if (shown.isEmpty()) return
    val close = remember { FocusRequester() }
    Dialog(onDismissRequest = { alerts.close() }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        // 映像を暗くしない
        val window = (LocalView.current.parent as? DialogWindowProvider)?.window
        SideEffect {
            window?.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            window?.setDimAmount(0f)
        }
        // 窓ができてからフォーカスできるまで何フレームか試す。「元に戻す」を押して消えたときも「警報を閉じる」へ戻す
        val undoable = alerts.undoable
        LaunchedEffect(undoable) {
            for (attempt in 0 until FOCUS_TRIES) {
                withFrameNanos { }
                if (runCatching { close.requestFocus() }.getOrDefault(false)) break
            }
        }
        Box(Modifier.ignoreHeldCenter().fillMaxSize().padding(horizontal = SAFE_HORIZONTAL, vertical = SAFE_VERTICAL)) {
            Column(
                Modifier
                    .align(Alignment.TopStart)
                    .widthIn(max = EEW_PANEL_WIDTH)
                    .background(Palette.Background.copy(alpha = EEW_PANEL_ALPHA), CardShape)
                    .padding(horizontal = 28.dp, vertical = 20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                shown.forEach { (_, held) -> EewText(held) }
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    DenpaButton(onClick = { alerts.close() }, modifier = Modifier.focusRequester(close)) {
                        Text(EEW_CLOSE, maxLines = 1, softWrap = false)
                    }
                    if (undoable) {
                        DenpaButton(onClick = onUndo, primary = false) {
                            Text(EEW_UNDO, maxLines = 1, softWrap = false)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun EewText(held: EewHeld) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            if (held.state == EewState.Cancelled) EEW_CANCELLED else EEW_TITLE,
            style = MaterialTheme.typography.titleLarge,
            color = Palette.OnVideoDanger,
        )
        if (held.replayed) eewAnnounced(held.at)?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = Palette.OnScrimMuted) }
        if (held.state == EewState.Warning) {
            // sonae の文は改行で地域を分けてくる
            Text(held.body, style = MaterialTheme.typography.bodyLarge, color = Palette.OnVideoDanger)
            if (!held.tuned) eewReasonLine(held.reason)?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = Palette.OnScrimMuted) }
        }
    }
}

/** 出している間に時計を進める間 (ミリ秒) */
private const val TICK_MS = 15_000L

/** 「警報を閉じる」にフォーカスするのを試すフレーム数 */
private const val FOCUS_TRIES = 10

/** 文のパネルの幅の上限と、地の濃さ (映像を少し覗かせる) */
private val EEW_PANEL_WIDTH = 760.dp
private const val EEW_PANEL_ALPHA = 0.92f
