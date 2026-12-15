package io.github.danything.denpatv.data

import androidx.compose.runtime.Immutable

/**
 * 録画の一覧のカードの並び。**画面に出す並びはここだけで作る** (denpa のホームの「まとめて表示」と同じ単位で、番組ごとにまとめる)。
 * フォーカスし直す先・先読みの前後・消えたときの隣は、どれもこの並びから引く。
 *
 * - 番組ごとの一覧 (`open` が null): 録画中はまとめずに先頭。2 本以上ある番組は 1 枚のカード (`SeriesCard`)、1 本の番組はふつうのカード。
 *   番組どうしは最新の回の放送の遅い順 (`recordings` は denpa の並びのまま、放送の遅い順で渡す)
 * - 開いた番組の中 (`open` がその番組のキー): その番組の回だけを放送順 (第 1 話が上)
 * - まとめるキー (`groupKey`) が無い回 (古い denpa) は、1 本だけの番組になる
 * - **開いた番組が 1 本以下になったら閉じる** (どの端末で消しても)。そのときの `open` は null
 */
@Immutable
class RecordingGroups(val recordings: List<Recording>, open: String?) {
    /** 開いている番組のキー。2 本以上ある番組だけ (1 本以下になったら null) */
    val open: String?

    val cards: List<GroupCard>

    init {
        val finished = recordings.filterNot { it.recording }
        val episodes = finished.filter { open != null && it.groupKey == open }
        this.open = open.takeIf { episodes.size >= 2 }
        cards = if (this.open != null) {
            episodes.sortedBy { it.startAt }.map(::EpisodeCard)
        } else {
            // キーの無い回は id でまとめる (Long と String は混ざらない)
            val series = finished.groupBy { it.groupKey ?: it.id }
            recordings.filter { it.recording }.map(::EpisodeCard) + series.values.map { items ->
                if (items.size == 1) EpisodeCard(items[0]) else SeriesCard(items[0].groupKey!!, items.sortedBy { it.startAt })
            }
        }
    }

    /** その録画が入っているカード (開いていない番組の回なら、その番組のカード)。一覧に無ければ null */
    fun cardOf(id: Long): GroupCard? = cards.firstOrNull { id in it.ids }

    /** その録画が入っているカードの位置 */
    fun indexOf(id: Long): Int? = cards.indexOfFirst { id in it.ids }.takeIf { it >= 0 }

    /** 番組ごとの一覧 (開いていなければ自分) */
    fun closed(): RecordingGroups = if (open == null) this else RecordingGroups(recordings, null)

    /**
     * `id` にフォーカスしていた。新しい並び `after` でフォーカスする録画を返す。残っていればそのまま、消えていればこの並び (消える前) で
     * 隣 (同じカードのほかの回、後ろのカード、無ければ前のカード) のうち残っているもの。
     * 開いた番組が全部消えたら、番組ごとの一覧でその番組の隣。何も残っていなければ null
     */
    fun next(id: Long, after: RecordingGroups): Long? {
        val alive = after.recordings.mapTo(HashSet()) { it.id }
        if (id in alive) return id
        listOf(this, closed()).distinct().forEach { level ->
            val at = level.cards.indexOfFirst { id in it.ids }
            if (at < 0) return@forEach
            val order = listOf(level.cards[at]) + level.cards.drop(at + 1) + level.cards.take(at).reversed()
            order.forEach { card -> card.ids.firstOrNull { it in alive }?.let { return it } }
        }
        return null
    }
}

/** 一覧のカード 1 枚 */
@Immutable
sealed interface GroupCard {
    /** 格子のキー (録画は id、番組は `series:` とキー) */
    val key: Any

    /** フォーカスしたときに覚える録画 (まとめたカードは最新の回) */
    val recording: Recording

    /** このカードに入っている録画 */
    val ids: List<Long>
}

/** 録画 1 本のカード */
@Immutable
data class EpisodeCard(override val recording: Recording) : GroupCard {
    override val key: Any get() = recording.id
    override val ids: List<Long> get() = listOf(recording.id)
}

/** 2 本以上ある番組をまとめたカード。`episodes` は放送順 (古い回が先) */
@Immutable
data class SeriesCard(val group: String, val episodes: List<Recording>) : GroupCard {
    override val key: Any get() = "series:$group"
    override val recording: Recording get() = episodes.last()
    override val ids: List<Long> get() = episodes.map { it.id }

    /** 番組名 (最新の回のもの。無ければ番組名そのもの) */
    val name: String get() = recording.groupName ?: recording.title

    /** まだ観ていない回の数 */
    val unwatchedCount: Int get() = episodes.count { it.unwatched }

    /** 開いた直後にフォーカスする回: いちばん古い未視聴の回。無ければ最新の回 */
    val firstFocus: Recording get() = episodes.firstOrNull { it.unwatched } ?: recording

    /** 「3 本・未視聴 2 本」(未視聴が無ければ本数だけ) */
    val countLabel: String get() = "${episodes.size} 本" + if (unwatchedCount > 0) "・未視聴 $unwatchedCount 本" else ""
}
