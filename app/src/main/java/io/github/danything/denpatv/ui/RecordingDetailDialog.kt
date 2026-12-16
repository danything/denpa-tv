package io.github.danything.denpatv.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import io.github.danything.denpatv.data.AudioSide
import io.github.danything.denpatv.data.Recording
import io.github.danything.denpatv.data.RecordingDetail
import io.github.danything.denpatv.data.Unauthorized
import io.github.danything.denpatv.data.chasing
import io.github.danything.denpatv.data.codecLabels
import io.github.danything.denpatv.data.dualMonoLabels
import io.github.danything.denpatv.data.programMeta
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * 録画の詳細 (カードの長押しで開く)。中身の並びは `ProgramDetailDialog` (ライブ・再生中と同じもの)。
 *
 * - ボタンは **「続きから再生 (0:14:22)」(続きがあれば) → 「最初から」→「削除」→「閉じる」**。開いたときは先頭にフォーカスする
 *   (決定の押し間違いで消えないように)。続きが無ければ「再生」。録画中の録画は「再生」の代わりに「追っかけ再生」
 * - 削除はブラウザの denpa と同じ2回押し
 * - 説明は別の API (`api/recordings/<id>/detail`) から開いたときに取る。取れなければ出さない
 * - **録画は番組表の API (`api/programs/<id>`) を引かない。** 番組表の行は終わると消え・入れ替わり、番組 ID も使い回されるので、
 *   録り始めに写した録画自身の中身 (`detail`) だけを出す (番組表を引くのはライブと番組表の詳細だけ)
 */
@Composable
fun RecordingDetailDialog(
    repo: Repository,
    recording: Recording,
    /** 観る。true なら続きではなく頭から */
    onPlay: (fromStart: Boolean) -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit,
    onUnauthorized: () -> Unit,
) {
    val delete = rememberTwoPress()
    val resume = recording.resumeMs?.takeIf { it > 0 }
    val play = if (recording.chasing) "追っかけ再生" else "再生"
    val actions = buildList {
        if (resume != null) {
            add(DetailAction("続きから$play (${position(resume)})", primary = true) { onPlay(false) })
            add(DetailAction("最初から") { onPlay(true) })
        } else {
            add(DetailAction(play, primary = true) { onPlay(false) })
        }
        add(DetailAction(deleteLabel(delete.armed)) { if (delete.press()) onDelete() })
        add(DetailAction(CLOSE, onClick = onDismiss))
    }
    // 後ろに録画の画像をうすく敷く (一覧の上で開くとき。映像の上で開くときは映像が見えるので敷かない)
    val facts = recordingFacts(recording, rememberRecordingDetail(repo, recording, onUnauthorized))
    ProgramDetailDialog(facts, actions, onDismiss, backdrop = repo.url(recording.poster), token = repo.token)
}

/**
 * 再生の画面 (録画・追っかけ) の決定の長押し・情報キーで開く詳細。一覧のものと同じ中身で、ボタンは **「削除」→「閉じる」**
 * (閉じるはどの詳細でも右の端)。**開いたときは「閉じる」にフォーカスする** (映像に戻るだけ)。映像は止めも動かしもしない。戻る・「閉じる」で閉じて映像に戻る (フォーカスは PlayerFrame が取り戻す)
 */
@Composable
fun PlayerDetailDialog(repo: Repository, recording: Recording, onDelete: () -> Unit, onClose: () -> Unit, onUnauthorized: () -> Unit) {
    val delete = rememberTwoPress()
    // 並びは一覧の詳細と同じ (閉じるが右の端)。開いたときは閉じるにフォーカスする (決定の押し間違いで消えないように。映像に戻るだけ)
    val actions = listOf(
        DetailAction(deleteLabel(delete.armed)) { if (delete.press()) { onClose(); onDelete() } },
        DetailAction(CLOSE, initial = true, onClick = onClose),
    )
    // 観た位置は出さない (一覧で読んだときのもので、観ているいまの位置とずれる)
    ProgramDetailDialog(recordingFacts(recording, rememberRecordingDetail(repo, recording, onUnauthorized), watched = false), actions, onClose, overVideo = true)
}

/** 番組の中身を取る (開いたときに1度)。取れなければ null のまま */
@Composable
private fun rememberRecordingDetail(repo: Repository, recording: Recording, onUnauthorized: () -> Unit): RecordingDetail? {
    val detail by produceState<RecordingDetail?>(null, recording.id) {
        value = try {
            repo.api.recordingDetail(repo.base, recording.id)
        } catch (_: Unauthorized) {
            onUnauthorized()
            null
        }
    }
    return detail
}

/** 録画の詳細の中身。ラベルは形式 (AV1 / H.265 / H.264 / 元の TS) と音声、録画中なら頭に「● 録画中」。観た位置があれば進行バー */
internal fun recordingFacts(recording: Recording, detail: RecordingDetail?, watched: Boolean = true): DetailFacts {
    val end = recording.durationMs?.let { recording.startAt + it } ?: recording.endAt
    val length = recording.durationMs ?: end?.minus(recording.startAt)
    val resume = recording.resumeMs?.takeIf { it > 0 && watched }
    return DetailFacts(
        title = recording.title,
        meta = programMeta(recording.serviceName, recording.startAt, end),
        service = recording.serviceName,
        chips = (if (recording.recording) emptyList() else recording.codecLabels) + recordingAudioLabels(recording),
        badge = if (recording.recording) RECORDING_BADGE else null,
        progress = if (resume != null && length != null && length > 0) resume to length else null,
        progressLabel = resume?.let { "${position(it)} まで観た" },
        description = detail?.description.orEmpty(),
        extended = detail?.extended?.toList().orEmpty(),
    )
}

/**
 * 録画の音声のラベル。音声ごとに1つ (デュアルモノは「主音声 / 副音声」)。denpa が名前を言っていない既定の1本 (「音声」) は出さない
 */
private fun recordingAudioLabels(recording: Recording): List<String> =
    recording.audios.map { it.stream }.distinct().mapNotNull { stream ->
        val dual = dualMonoLabels(recording.audios, stream)
        if (dual != null) {
            "${dual[AudioSide.Main]} / ${dual[AudioSide.Sub]}"
        } else {
            recording.audios.firstOrNull { it.stream == stream && it.side == "both" }?.label?.takeIf { it.isNotBlank() && it != "音声" }
        }
    }.distinct()

/**
 * 再生の画面 (録画・追っかけ) から録画を消す。消せたら一覧から抜き、戻ったときに隣のカードにフォーカスするようにして `onDeleted`
 * (一覧へ戻る)。録画中などで断られたら1行知らせる
 */
fun CoroutineScope.deleteFromPlayer(
    repo: Repository,
    id: Long,
    flash: (String) -> Unit,
    onUnauthorized: () -> Unit,
    onDeleted: () -> Unit,
) = launch {
    val done = try {
        repo.api.deleteRecording(repo.base, id)
    } catch (_: Unauthorized) {
        return@launch onUnauthorized()
    }
    if (!done) return@launch flash(NOT_DELETED)
    repo.focusOnReturn = repo.forgetRecording(id)
    onDeleted()
}

/** 消せなかったときの1行 (一覧・再生の画面) */
const val NOT_DELETED = "削除できませんでした (録画中は削除できません)"

/** 再生位置 (1:02:03) */
fun position(ms: Long): String {
    val s = ms / 1000
    return "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60)
}
