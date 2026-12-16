package io.github.danything.denpatv

import io.github.danything.denpatv.data.EpisodeCard
import io.github.danything.denpatv.data.Recording
import io.github.danything.denpatv.data.RecordingGroups
import io.github.danything.denpatv.data.SeriesCard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RecordingGroupsTest {
    private fun rec(id: Long, group: String? = null, recording: Boolean = false, watched: Boolean = false) =
        Recording(id = id, title = "回 $id", startAt = id * 1_000, groupKey = group, groupName = group?.let { "番組$it" }, recording = recording, resumeMs = if (watched) 1 else null)

    /** denpa の並び (放送の遅い順) */
    private fun newestFirst(vararg items: Recording) = items.sortedByDescending { it.startAt }

    private val sample = newestFirst(rec(1, "A"), rec(2), rec(3, "A", watched = true), rec(4, "B"), rec(5, "A"))

    @Test
    fun 番組ごとにまとめて最新の回の遅い順() {
        val groups = RecordingGroups(sample, null)
        assertNull(groups.open)
        assertEquals(listOf("series:A", 4L, 2L), groups.cards.map { it.key })
        val series = groups.cards[0] as SeriesCard
        // 中は放送順。画像と名前は最新の回
        assertEquals(listOf(1L, 3L, 5L), series.ids)
        assertEquals(5L, series.recording.id)
        assertEquals("番組A", series.name)
        assertEquals("3 本・未視聴 2 本", series.countLabel)
        // 1 本だけの番組はふつうのカード
        assertTrue(groups.cards[1] is EpisodeCard)
    }

    @Test
    fun 未視聴が無ければ本数だけ() {
        val series = RecordingGroups(newestFirst(rec(1, "A", watched = true), rec(2, "A", watched = true)), null).cards.single() as SeriesCard
        assertEquals("2 本", series.countLabel)
        assertEquals(0, series.unwatchedCount)
        // 未視聴が無ければ最新の回から
        assertEquals(2L, series.firstFocus.id)
    }

    @Test
    fun 録画中はまとめずに先頭() {
        val groups = RecordingGroups(newestFirst(rec(9, "A", recording = true)) + sample, null)
        assertEquals(listOf(9L, "series:A", 4L, 2L), groups.cards.map { it.key })
        assertEquals(3, (groups.cards[1] as SeriesCard).episodes.size)
        // 録り終えたら番組にまとまる: フォーカスし直す先はその番組のカード
        val finished = RecordingGroups(newestFirst(rec(9, "A")) + sample, null)
        assertEquals("series:A", finished.cardOf(9)?.key)
    }

    @Test
    fun 開いた番組の中は放送順() {
        val groups = RecordingGroups(sample, "A")
        assertEquals("A", groups.open)
        assertEquals(listOf(1L, 3L, 5L), groups.cards.map { it.key })
        assertTrue(groups.cards.all { it is EpisodeCard })
        // 開いた直後はいちばん古い未視聴の回
        assertEquals(1L, (RecordingGroups(sample, null).cards[0] as SeriesCard).firstFocus.id)
        // 1 本だけの番組・無い番組は開かない
        assertNull(RecordingGroups(sample, "B").open)
        assertNull(RecordingGroups(sample, "Z").open)
    }

    @Test
    fun 消して1本になったら閉じて残った回へ() {
        val before = RecordingGroups(newestFirst(rec(1, "A"), rec(2), rec(3, "A")), "A")
        val after = RecordingGroups(newestFirst(rec(1, "A"), rec(2)), "A")
        assertNull(after.open)
        val next = before.next(3, after)
        assertEquals(1L, next)
        assertTrue(after.cardOf(next!!) is EpisodeCard)
        // 開いた中で消して 2 本残れば、開いたまま隣の回 (後ろ、無ければ前)
        val three = RecordingGroups(sample, "A")
        val two = RecordingGroups(sample.filterNot { it.id == 3L }, "A")
        assertEquals("A", two.open)
        assertEquals(5L, three.next(3, two))
    }

    @Test
    fun 最後の1本が消えたら番組ごとの一覧で隣へ() {
        val before = RecordingGroups(sample, "A")
        // ほかの端末で番組の回が全部消えた
        val after = RecordingGroups(sample.filterNot { it.groupKey == "A" }, "A")
        assertNull(after.open)
        assertEquals(4L, before.next(5, after))
        // 番組ごとの一覧でまとめたカードの回が消えても、残っている回があればそのカードのまま
        val closed = RecordingGroups(sample, null)
        val fewer = RecordingGroups(sample.filterNot { it.id == 5L }, null)
        assertEquals("series:A", fewer.cardOf(closed.next(5, fewer)!!)?.key)
        // 何も残らなければ null
        assertNull(closed.next(5, RecordingGroups(emptyList(), null)))
    }

    @Test
    fun キーが無ければ今までどおり() {
        val old = newestFirst(rec(1), rec(2), rec(3))
        val groups = RecordingGroups(old, null)
        assertEquals(listOf(3L, 2L, 1L), groups.cards.map { it.key })
        // 消したら後ろ (古いほう) の隣、いちばん古いものなら前
        assertEquals(1L, groups.next(2, RecordingGroups(old.filterNot { it.id == 2L }, null)))
        assertEquals(2L, groups.next(1, RecordingGroups(old.filterNot { it.id == 1L }, null)))
    }

    /** 開いている番組と同じ番組の録画中の回は、開いた中には出ない (番組ごとの一覧の先頭にある) */
    @Test
    fun 開いた番組の録画中の回は中に出ない() {
        val recordings = newestFirst(rec(9, "A", recording = true)) + sample
        val groups = RecordingGroups(recordings, "A")
        assertEquals(listOf(1L, 3L, 5L), groups.cards.map { it.key })
        assertNull(groups.cardOf(9))
        assertEquals(9L, groups.closed().cardOf(9)?.key)
    }

    /** 別の番組を開いているときに消した回は、番組ごとの一覧で隣を探す (見つかった隣は開いた中に無いので、画面は番組を閉じてからフォーカスする) */
    @Test
    fun 別の番組を開いているときに消した回の隣() {
        val before = RecordingGroups(sample, "A")
        val after = RecordingGroups(sample.filterNot { it.id == 4L }, "A")
        assertEquals("A", after.open)
        val next = before.next(4, after)
        assertEquals(2L, next)
        assertNull(after.cardOf(next!!))
        assertEquals(2L, after.closed().cardOf(next)?.key)
    }

    @Test
    fun まとめたカードがふつうのカードより下() {
        val groups = RecordingGroups(newestFirst(rec(1, "A"), rec(2, "A"), rec(3)), null)
        assertEquals(listOf(3L, "series:A"), groups.cards.map { it.key })
        assertEquals(1, groups.indexOf(1))
    }

    /** 1 本の番組が 2 本になると、カードのキーが替わる (画面はその録画が入っているカードへフォーカスし直す) */
    @Test
    fun 一本の番組が二本になるとカードが替わる() {
        val before = RecordingGroups(newestFirst(rec(1, "A"), rec(3)), null)
        val after = RecordingGroups(newestFirst(rec(1, "A"), rec(2, "A"), rec(3)), null)
        assertEquals(1L, before.cardOf(1)?.key)
        assertEquals(1L, before.next(1, after))
        assertEquals("series:A", after.cardOf(1)?.key)
    }

    /** まとめたカードの最新の回 (フォーカスしたときに覚える録画) が消えても、残った回で同じカードを引ける */
    @Test
    fun まとめたカードの最新の回が消えても同じカード() {
        val before = RecordingGroups(sample, null)
        val after = RecordingGroups(sample.filterNot { it.id == 5L }, null)
        val next = before.next(5, after)!!
        assertEquals(before.cardOf(5)?.key, after.cardOf(next)?.key)
        // 新しい回がまとまって最新の回が替わっても、前に覚えた回で同じカードを引ける
        val newer = RecordingGroups(newestFirst(rec(7, "A")) + sample, null)
        assertEquals(7L, newer.cardOf(5)?.recording?.id)
    }

    @Test
    fun 閉じた番組の回はその番組のカード() {
        val groups = RecordingGroups(sample, null)
        assertEquals("series:A", groups.cardOf(1)?.key)
        assertEquals(0, groups.indexOf(3))
        assertEquals(2, groups.indexOf(2))
        assertNull(groups.cardOf(99))
    }
}
