package io.github.danything.denpatv.data

import androidx.compose.runtime.Immutable
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull

/**
 * denpa の `GET /api/services` の1件 (denpa の docs/api.md)。URL は denpa のルートからの相対 (`api/…`)
 */
@Immutable
@Serializable
data class Service(
    val id: Long,
    val type: String,
    val name: String,
    val remoteControlKey: Int? = null,
    val logo: String? = null,
    val live: String,
    /** いま放送中の番組。番組表に無ければ null */
    val now: NowProgram? = null,
    /** 実況のチャンネル (`jk1` など)。実況の無い局と、世帯の設定 (連携の「実況」) がオフなら null */
    val jikkyo: String? = null,
    /**
     * ブラウザの denpa のライブの一覧に出る局か (denpa の `airing`)。この値を返さない古い denpa なら null。
     * 読むのは拡張プロパティの `airing` から
     */
    @SerialName("airing") val listed: Boolean? = null,
)

/**
 * テレビに出ている番号。地上波はリモコン番号、BS/CS は3桁の番号 (BS朝日1 = 151)。
 * denpa の画面と同じ決め方 (`format.ts` の `channelNumber`)。`id` は `ネットワーク × 100000 + サービス ID`
 */
val Service.number: Int?
    get() = remoteControlKey ?: if (type == "GR") null else (id % 100_000).toInt()

/**
 * いま放送しているか。**ブラウザの denpa のライブの一覧と同じ局だけ。** denpa が返す `airing` (`listed`) をそのまま使う。
 * 本チャンネルと同じ番組を流しているサブチャンネル (NHK総合2、Eテレ2・3 など) は、番組名が空のときも、
 * 本チャンネルと同じ番組名のときもある。後者はアプリの側では見分けられないので、denpa の判定に任せる。
 * `airing` を返さない古い denpa のときだけ、名前のある番組をいま放送している局とみなす
 */
val Service.airing: Boolean get() = listed ?: (now?.title?.isNotBlank() == true)

/** 放送している局だけ。番組表がまだ空などで1つも無ければ、全部 (何も選べなくならないように) */
fun airing(services: List<Service>): List<Service> = services.filter { it.airing }.ifEmpty { services }

/**
 * 隣の局 (`step` は -1 で前、1 で次。端は反対の端へ回る)。**放送していない局 (同じものを流しているサブチャンネル) は飛ばす。**
 * いまの局が放送していなくても、その位置から隣の放送している局へ。いまの局が一覧から消えていたら頭から。
 * 一覧が空 (スキャンし直している最中など) なら null — 呼ぶ側は映しているものを続ける
 */
fun neighbor(services: List<Service>, currentId: Long, step: Int): Service? {
    if (services.isEmpty()) return null
    val candidates = airing(services).map { it.id }.toSet()
    val at = services.indexOfFirst { it.id == currentId }
    if (at < 0) return services.first { it.id in candidates }
    return (1..services.size).asSequence()
        .map { services[Math.floorMod(at + step * it, services.size)] }
        .first { it.id in candidates }
}

/**
 * 数字キー (`liveChannelKey`) で選ぶ局。リモコン番号 (`remoteControlKey`) が `key` の局のうち、**いまの種別 (地上波 / BS など。`currentType`)
 * を先に** (地上波の 1 と BS の 1 があれば、地上波を観ているなら地上波の 1)、次に放送している局 (同じものを流しているサブチャンネルより
 * 本放送)、あとは一覧の並び。無ければ null
 */
fun remoteKeyService(services: List<Service>, key: Int, currentType: String?): Service? =
    services.filter { it.remoteControlKey == key }
        .sortedWith(compareBy<Service>({ it.type != currentType }, { !it.airing }))
        .firstOrNull()

/** 種別の並びと名前 (denpa の局の一覧と同じ並びと呼び名。スカパー！プレミアムの局は denpa がライブに出さない (`airing` が false) ので、ふだんは列に出ない) */
val SERVICE_TYPES = listOf("GR" to "地上波", "BS" to "BS", "CS" to "CS", "CATV" to "ケーブル", "SKY" to "スカパー！プレミアム")

/** 局のいま放送中の番組 (`now`)。時刻は UNIX ミリ秒 */
@Immutable
@Serializable
data class NowProgram(
    val title: String,
    val startAt: Long,
    val endAt: Long,
    /** 選べる音声 (デュアルモノの主・副を見分ける・エンコードする音声を選ぶ。`DenpaAudio`)。番組表に無ければ空 */
    val audios: List<DenpaAudio> = emptyList(),
    /**
     * 録る予定か (予約済みか録画中。競合で弾かれた・録り終えたものは false) と、いま録っている最中か。ライブの「録画」のボタンの印
     */
    val reserved: Boolean = false,
    val recording: Boolean = false,
    /** 番組 ID (`GET api/programs/<id>` で中身を引く。ライブの詳細)。無ければ詳細は `now` のぶんだけ */
    val id: Long? = null,
) {
    /** 残り (分。切り上げ) */
    fun remainingMinutes(at: Long): Long = ((endAt - at).coerceAtLeast(0) + 59_999) / 60_000
}

/** `GET /api/recordings` の1件。使う鍵だけ (ほかは読み捨てる) */
@Immutable
@Serializable
data class Recording(
    val id: Long,
    val title: String,
    val serviceName: String? = null,
    val startAt: Long,
    val durationMs: Long? = null,
    val poster: String? = null,
    val files: List<RecordingFile> = emptyList(),
    /** 続きの位置 (ミリ秒)。無い・null なら頭から */
    val resumeMs: Long? = null,
    /**
     * 末尾まで観た時刻 (ミリ秒)。まだなら `JsonNull` (`unwatched`)。形式は問わない (バージョンのずれで一覧ごと読めなくならないように)
     */
    val watchedAt: JsonElement = JsonNull,
    /** 予定の終わり (UNIX ミリ秒)。追っかけで観た位置を預けるときの尺に使う */
    val endAt: Long? = null,
    /** いま録っている。`files` は伸びている元の TS だけなので、`chase` で観る */
    val recording: Boolean = false,
    /** 追っかけ再生のエンドポイント (`api/recordings/<id>/chase`)。元の TS がある間だけ */
    val chase: String? = null,
    /** CM 飛ばしを観はじめに入れてよいか (ロゴでの判定に失敗した録画は false)。無ければ入れてよい */
    val cmReliable: Boolean = true,
    /** 選べる音声 (デュアルモノの主・副を見分ける・エンコードする音声を選ぶ。`DenpaAudio`)。番組表に無かった録画は空 */
    val audios: List<DenpaAudio> = emptyList(),
    /**
     * 番組 (シリーズ) のまとめるキーと番組名 (denpa のホームの「まとめて表示」と同じ。`RecordingGroups`)。
     * 古い denpa (v2.78.0 より前) は送らない。そのときは 1 本だけの番組として並べる
     */
    val groupKey: String? = null,
    val groupName: String? = null,
)

/** 追っかけで観るか (録画中で、追っかけのエンドポイントがある) */
val Recording.chasing: Boolean get() = recording && chase != null

/** 観た割合 (0..1)。続きの位置か長さが分からなければ null */
val Recording.watched: Float?
    get() {
        val at = resumeMs ?: return null
        val length = durationMs?.takeIf { it > 0 } ?: return null
        return (at.toFloat() / length).coerceIn(0f, 1f)
    }

/**
 * まだ観ていない (番組名の先頭の点。ブラウザの denpa と同じ: 観終えた時刻も続きの位置も無い。途中まで観たものは観た割合のバーで分かる)
 */
val Recording.unwatched: Boolean get() = watchedAt == JsonNull && resumeMs == null

/** ラベルにする形式の名前 (AV1 / H.265 / H.264 / 元の TS)。並びは軽いものから */
val Recording.codecLabels: List<String>
    get() = listOf("av1" to "AV1", "hevc" to "H.265", "h264" to "H.264", "mpeg2" to "元の TS")
        .filter { (codec, _) -> files.any { it.codec == codec } }
        .map { it.second }

/** 長さ (30 分、1 時間 30 分。ブラウザの denpa と同じ) */
fun durationLabel(ms: Long): String {
    val minutes = (ms + 30_000) / 60_000
    return if (minutes < 60) "$minutes 分" else "${minutes / 60} 時間" + if (minutes % 60 == 0L) "" else " ${minutes % 60} 分"
}

/**
 * 番組の中身 (`GET api/recordings/<id>/detail`)。説明と、放送の詳細 (見出し → 本文)。取れなければ、呼ぶ側は出さないだけ
 */
@Serializable
data class RecordingDetail(
    val description: String = "",
    val extended: Map<String, String> = emptyMap(),
)

/** 録画の出せるファイル。`source` は encoded / alt / ts、`codec` は av1 / hevc / h264 / mpeg2。使う鍵だけ (開くのは `playback` が選んだもの。`PlaybackPaths.file`) */
@Immutable
@Serializable
data class RecordingFile(
    val source: String,
    val codec: String,
)
