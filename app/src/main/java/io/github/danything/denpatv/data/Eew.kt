package io.github.danything.denpatv.data

import kotlinx.serialization.Serializable
import java.text.ParseException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/*
 * **緊急地震速報の通知 (`api/events` の `eew`) を受けて、何をするかを決める。** 純粋な関数で、決まりは denpa の `src/lib/eew.ts` と同じ。
 * 詳しくは denpa の docs/player.md「緊急地震速報」と docs/api.md「変化の通知」。
 *
 * - 音を鳴らすのは、持っていない `tag` の、`replay` でない警報を受けたときだけ。続報・取消・`replay` では鳴らさない
 * - 切り替えるのは、サーバが `tune` を true にし、まだその `tag` で切り替えておらず、「警報を閉じる」も「元に戻す」も押しておらず、
 *   切り替えられる画面 (アプリが前に出ていて、ライブ・追っかけ・録画を再生している) で、いま観ている局が NHK総合 (`nhk`) でないときだけ
 * - 「警報を閉じる」を押した `tag` は、`replay` でない取消が来たときだけ出し直す
 * - 取消では局を戻さない
 */

/** 見出し。sonae の `title` は使わない (URL が漏れても見出しは書き換えられない)。ブラウザの denpa と同じ文 */
const val EEW_TITLE = "緊急地震速報 (警報) 強い揺れに警戒"

/** 取り消されたときの文 */
const val EEW_CANCELLED = "緊急地震速報は取り消されました"

/** 受けてから自動で消すまで (ミリ秒)。サーバが `tag` を持つ長さと同じ */
const val EEW_KEEP_MS = 10 * 60_000L

/** 「元に戻す」と「警報を閉じる」のボタン (ブラウザの denpa と同じ文) */
const val EEW_UNDO = "元に戻す"
const val EEW_CLOSE = "警報を閉じる"

enum class EewState { Warning, Cancelled }

/** 届いた `eew` の中身 (denpa の docs/api.md)。`serviceId` と `nhk` は `services.id` (ARIB の service_id ではない) */
data class EewNotice(
    val tag: String,
    val state: EewState,
    val body: String,
    val serviceId: Long?,
    val nhk: List<Long>,
    val tune: Boolean,
    val reason: String?,
    val replay: Boolean,
    /** 気象庁の発表の時刻 (sonae の `timestamp` のまま。ISO 8601) */
    val at: String,
)

/** 「元に戻す」で戻る先 */
sealed interface EewBack {
    /** ライブの局 (`services.id`) */
    data class Live(val serviceId: Long) : EewBack

    /** 録画 (追っかけも) の、観ていた位置 */
    data class Watch(val recordingId: Long, val positionMs: Long) : EewBack
}

/** `tag` ごとに持つもの */
data class EewHeld(
    val state: EewState,
    val body: String,
    val at: String,
    /** 切り替えなかった理由 (サーバの `reason`) */
    val reason: String?,
    /** 繋がったときに送り直された文 (`replay`) だけを持っている。発表の時刻を添えて出す */
    val replayed: Boolean,
    /** この `tag` で切り替えた */
    val tuned: Boolean = false,
    /** 「警報を閉じる」を押した */
    val closed: Boolean = false,
    /** 「警報を閉じる」か「元に戻す」を押した。この `tag` ではもう切り替えない */
    val settled: Boolean = false,
    /** 「元に戻す」で戻る先。切り替えたときだけ持つ */
    val back: EewBack? = null,
    /** 受けた時刻 (端末の時計の UNIX ms)。`EEW_KEEP_MS` たったら捨てる */
    val received: Long,
)

/** 受けたときの様子 */
data class EewScene(
    val now: Long,
    /** 切り替えられるか (アプリが前に出ていて、ライブ・追っかけ・録画を再生している) */
    val canTune: Boolean,
    /** ライブでいま観ている局 (`services.id`)。追っかけ・録画・ほかの画面では null */
    val watching: Long?,
)

/** 受けた結果。`tune` は切り替える先の局 (切り替えないなら null) */
data class EewStep(val alerts: Map<String, EewHeld>, val sound: Boolean, val tune: Long?)

@Serializable
private data class EewBody(
    val tag: String,
    val state: String,
    val body: String,
    val serviceId: Long?,
    val nhk: List<Long>,
    val tune: Boolean,
    val reason: String?,
    val replay: Boolean,
    val at: String,
)

/** 届いた中身を読む。形式に合わなければ null (読み捨てる) */
fun eewNotice(data: String): EewNotice? {
    val body = runCatching { lenientJson.decodeFromString(EewBody.serializer(), data) }.getOrNull() ?: return null
    if (body.tag.isEmpty()) return null
    val state = when (body.state) {
        "warning" -> EewState.Warning
        "cancelled" -> EewState.Cancelled
        else -> return null
    }
    return EewNotice(body.tag, state, body.body, body.serviceId, body.nhk, body.tune, body.reason, body.replay, body.at)
}

/** 受けてから `EEW_KEEP_MS` たったものを捨てる */
fun pruneEew(alerts: Map<String, EewHeld>, now: Long): Map<String, EewHeld> =
    alerts.filterValues { now - it.received < EEW_KEEP_MS }

/**
 * **通知を受けて、持つものと、鳴らすか・切り替えるかを決める。** 切り替えるときは、その `tag` を切り替え済みにしておく
 * (戻る先 `back` は呼ぶ側が入れる。いま観ているものは画面から引く)
 */
fun eewStep(alerts: Map<String, EewHeld>, notice: EewNotice, scene: EewScene): EewStep {
    val kept = pruneEew(alerts, scene.now)
    val held = kept[notice.tag]
    fun none(next: Map<String, EewHeld> = kept) = EewStep(next, sound = false, tune = null)
    fun put(next: EewHeld) = kept + (notice.tag to next)
    val fresh = EewHeld(notice.state, notice.body, notice.at, notice.reason, replayed = notice.replay, received = scene.now)

    if (notice.replay) {
        // 閉じた `tag` は出さない。持っている文は、手元が警報で届いたのが取消のときだけ替える
        if (held?.closed == true) return none()
        if (held == null) {
            // 消す時刻は発表から数える (サーバも受けてから 10 分持つので、受けた時刻から数えると最長 20 分出る)
            val received = eewInstant(notice.at)?.coerceAtMost(scene.now) ?: scene.now
            return none(put(fresh.copy(reason = null, received = received)))
        }
        if (held.state == EewState.Warning && notice.state == EewState.Cancelled) {
            return none(put(held.copy(state = EewState.Cancelled, body = notice.body)))
        }
        return none()
    }

    if (notice.state == EewState.Cancelled) {
        // 閉じたあとでも、取消は出し直す。局は戻さない
        if (held == null) return none(put(fresh))
        return none(put(held.copy(state = EewState.Cancelled, body = notice.body, at = notice.at, closed = false, replayed = false)))
    }

    // 閉じた `tag` の続報は出し直さない。取り消された `tag` の警報 (再起動したサーバから) も出さない
    if (held?.closed == true || held?.state == EewState.Cancelled) return none()
    val tune = notice.serviceId?.takeIf {
        notice.tune &&
            held?.tuned != true &&
            held?.settled != true &&
            scene.canTune &&
            !(scene.watching != null && scene.watching in notice.nhk)
    }
    val next = (held ?: fresh).copy(
        state = EewState.Warning,
        body = notice.body,
        at = notice.at,
        reason = notice.reason,
        replayed = false,
        tuned = held?.tuned == true || tune != null,
    )
    return EewStep(put(next), sound = held == null, tune = tune)
}

/** 文の下に添える、切り替えなかった理由。`repeat` と `unmatched` には何も添えない (ブラウザの denpa と同じ文) */
fun eewReasonLine(reason: String?): String? = when (reason) {
    "no-service" -> "NHK総合を受信できないため、局を切り替えませんでした"
    "stale" -> "発表から時間がたっているため、局を切り替えませんでした"
    else -> null
}

/** 出している (閉じていない・10 分たっていない) ものを、受けた順に */
fun shownEew(alerts: Map<String, EewHeld>, now: Long): List<Pair<String, EewHeld>> =
    pruneEew(alerts, now).filterValues { !it.closed }.toList().sortedBy { it.second.received }

/** 「元に戻す」を出す `tag` (切り替え、まだ戻していないもののうち新しいもの) */
fun undoableEew(alerts: Map<String, EewHeld>, now: Long): String? =
    shownEew(alerts, now).lastOrNull { (_, held) -> held.tuned && !held.settled && held.back != null }?.first

/** 「警報を閉じる」。出している文を全部しまう。閉じた `tag` ではもう切り替えない */
fun closeEew(alerts: Map<String, EewHeld>, now: Long): Map<String, EewHeld> =
    alerts + shownEew(alerts, now).associate { (tag, held) -> tag to held.copy(closed = true, settled = true) }

/** 「元に戻す」を押した。この `tag` ではもう切り替えない (文は出したまま) */
fun settleEew(alerts: Map<String, EewHeld>, tag: String): Map<String, EewHeld> {
    val held = alerts[tag] ?: return alerts
    return alerts + (tag to held.copy(settled = true))
}

/** 発表の時刻 (ISO 8601。sonae は `toISOString` の形で送る) を UNIX ms に。読めなければ null */
fun eewInstant(at: String): Long? {
    for (pattern in ISO_PATTERNS) {
        val format = SimpleDateFormat(pattern, Locale.ROOT).apply {
            timeZone = TimeZone.getTimeZone("UTC")
            isLenient = false
        }
        try {
            return format.parse(at)?.time
        } catch (_: ParseException) {
        }
    }
    return null
}

/** 送り直された文に添える、発表の時刻 (「12:00 の発表」)。読めなければ null */
fun eewAnnounced(at: String, zone: TimeZone = TimeZone.getDefault()): String? =
    eewInstant(at)?.let { "${SimpleDateFormat("HH:mm", Locale.JAPAN).apply { timeZone = zone }.format(Date(it))} の発表" }

/** 秒の小数あり・なし。`X` は `Z` と `+09:00` のどちらも読む */
private val ISO_PATTERNS = listOf("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", "yyyy-MM-dd'T'HH:mm:ssXXX")
