package io.github.danything.denpatv.data

/**
 * 録画の一覧 (新しい順、全部)。古いものから片付けられるよう、画面は一番下のカードから開くので、
 * 少しずつではなく一度に全部読む (数百件まで。ポスターは見えたぶんだけ読む)。
 *
 * - 消したものは手元から抜く (読み直さない。並びが変わるとフォーカスし直す先がずれる)
 * - **読み直している最中に消したら、その答えから弾く** (消す前に作られた答えに混ざって戻りうる)
 * - **読み直しても変わっていない録画は、前のものをそのまま使う** (`reuse`)。denpa の通知 (録画が増えた・エンコードが終わった) で
 *   読み直すたびに全件が新しくなると、画面は変わっていないカードまで比べ直す。何も変わっていなければ一覧ごと前のまま
 */
class RecordingList(private val fetch: suspend () -> List<Recording>) {
    var items: List<Recording> = emptyList()
        private set
    /** 読み直しの答えに混ざりうる、消したもの (読み直したら空にする) */
    private val removed = mutableSetOf<Long>()

    /** 読み直す */
    suspend fun refresh() {
        val all = fetch()
        items = reuse(items, all.filterNot { it.id in removed })
        removed.clear()
    }

    /**
     * 消す。消す前の一覧を返す (画面が、その並び (`RecordingGroups`) で隣を決める。番組ごとにまとめた並びは画面の開き方で変わるので、
     * ここでは隣を決めない)
     */
    fun remove(id: Long): List<Recording> {
        val before = items
        removed += id
        items = items.filterNot { it.id == id }
        return before
    }
}

/** 消した録画と、消す前の一覧。一覧の画面が、消す前の並びで隣を決める (`RecordingGroups.next`) */
class Removed(val id: Long, val before: List<Recording>)

/** `fresh` のうち `old` と同じ中身の録画は `old` のものに替える。全部同じ (並びも) なら `old` をそのまま返す */
fun reuse(old: List<Recording>, fresh: List<Recording>): List<Recording> {
    if (old.isEmpty()) return fresh
    val before = old.associateBy { it.id }
    val merged = fresh.map { recording -> before[recording.id]?.takeIf { it == recording } ?: recording }
    return if (merged.size == old.size && merged.indices.all { merged[it] === old[it] }) old else merged
}
