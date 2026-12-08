package io.github.danything.denpatv

import io.github.danything.denpatv.data.DenpaEvent
import io.github.danything.denpatv.data.EEW_KEEP_MS
import io.github.danything.denpatv.data.EEW_TONE_RATE
import io.github.danything.denpatv.data.EewBack
import io.github.danything.denpatv.data.EewNotice
import io.github.danything.denpatv.data.EewScene
import io.github.danything.denpatv.data.EewState
import io.github.danything.denpatv.data.SseEvent
import io.github.danything.denpatv.data.closeEew
import io.github.danything.denpatv.data.denpaEvent
import io.github.danything.denpatv.data.eewAnnounced
import io.github.danything.denpatv.data.eewInstant
import io.github.danything.denpatv.data.eewNotice
import io.github.danything.denpatv.data.eewReasonLine
import io.github.danything.denpatv.data.eewStep
import io.github.danything.denpatv.data.eewTonePcm
import io.github.danything.denpatv.data.settleEew
import io.github.danything.denpatv.data.shownEew
import io.github.danything.denpatv.data.undoableEew
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.TimeZone

class EewTest {
    private val now = 1_800_000_000_000L
    private val nhk = 3273601024L
    private val other = 3273601032L
    private val playing = EewScene(now, canTune = true, watching = null)

    private fun notice(
        state: EewState = EewState.Warning,
        tag: String = "eew:1",
        tune: Boolean = true,
        reason: String? = null,
        replay: Boolean = false,
        body: String = "東京都で強い揺れ",
    ) = EewNotice(tag, state, body, nhk.takeIf { state == EewState.Warning }, listOf(nhk), tune, reason, replay, "2027-01-15T07:59:00.000Z")

    @Test
    fun 中身を読む() {
        val json = """{"tag":"eew:1","state":"warning","body":"…","serviceId":3273601024,"nhk":[3273601024],"tune":true,"reason":null,"replay":false,"at":"2026-12-08T03:00:00.000Z","extra":1}"""
        assertEquals(EewNotice("eew:1", EewState.Warning, "…", nhk, listOf(nhk), true, null, false, "2026-12-08T03:00:00.000Z"), eewNotice(json))
        assertEquals(DenpaEvent.Eew(eewNotice(json)!!), denpaEvent(SseEvent("eew", json)))
        // 取消は局も NHK総合も無い
        val cancelled = """{"tag":"eew:1","state":"cancelled","body":"","serviceId":null,"nhk":[],"tune":false,"reason":null,"replay":true,"at":"2026-12-08T03:00:00.000Z"}"""
        assertEquals(EewState.Cancelled, eewNotice(cancelled)?.state)
        // 形式に合わなければ読み捨てる (止めない)
        val warnings = mutableListOf<String>()
        assertNull(denpaEvent(SseEvent("eew", "not json"), warnings::add))
        assertNull(eewNotice(json.replace("\"warning\"", "\"forecast\"")))
        assertNull(eewNotice(json.replace("\"eew:1\"", "\"\"")))
        assertNull(eewNotice(json.replace("\"tune\":true", "\"tune\":\"yes\"")))
        assertEquals(1, warnings.size)
    }

    @Test
    fun 初めての警報で鳴らして切り替える() {
        val step = eewStep(emptyMap(), notice(), playing)
        assertTrue(step.sound)
        assertEquals(nhk, step.tune)
        assertTrue(step.alerts.getValue("eew:1").tuned)
        // 続報は文を替えるだけ (鳴らさない・切り替え直さない)
        val next = eewStep(step.alerts, notice(body = "東京都・神奈川県で強い揺れ"), playing)
        assertFalse(next.sound)
        assertNull(next.tune)
        assertEquals("東京都・神奈川県で強い揺れ", next.alerts.getValue("eew:1").body)
    }

    @Test
    fun 切り替えない場合() {
        // サーバが切り替えないと決めた (文は出し、理由を添える)
        val refused = eewStep(emptyMap(), notice(tune = false, reason = "no-service"), playing)
        assertTrue(refused.sound)
        assertNull(refused.tune)
        assertEquals("NHK総合を受信できないため、局を切り替えませんでした", eewReasonLine(refused.alerts.getValue("eew:1").reason))
        // 再生していない画面・裏に回っている
        assertNull(eewStep(emptyMap(), notice(), playing.copy(canTune = false)).tune)
        // NHK総合のライブを観ている
        assertNull(eewStep(emptyMap(), notice(), playing.copy(watching = nhk)).tune)
        assertEquals(nhk, eewStep(emptyMap(), notice(), playing.copy(watching = other)).tune)
        // 切り替えなかった報のあとに、切り替える続報が来れば切り替える
        assertEquals(nhk, eewStep(refused.alerts, notice(), playing).tune)
        // 「元に戻す」を押したら、同じ tag ではもう切り替えない (再起動したサーバが tune を true で送り直しても)
        val tuned = eewStep(emptyMap(), notice(), playing).alerts
        val settled = settleEew(tuned.mapValues { it.value.copy(tuned = false) }, "eew:1")
        assertNull(eewStep(settled, notice(), playing).tune)
    }

    @Test
    fun 閉じたあとは取消だけ出し直す() {
        val first = eewStep(emptyMap(), notice(), playing).alerts
        val closed = closeEew(first, now)
        assertTrue(shownEew(closed, now).isEmpty())
        // 続報と送り直しは出さない
        assertTrue(shownEew(eewStep(closed, notice(), playing).alerts, now).isEmpty())
        assertTrue(shownEew(eewStep(closed, notice(replay = true), playing).alerts, now).isEmpty())
        assertTrue(shownEew(eewStep(closed, notice(EewState.Cancelled, replay = true), playing).alerts, now).isEmpty())
        // 取消は出す。局は戻さない
        val cancelled = eewStep(closed, notice(EewState.Cancelled), playing)
        assertNull(cancelled.tune)
        assertFalse(cancelled.sound)
        assertEquals(EewState.Cancelled, shownEew(cancelled.alerts, now).single().second.state)
    }

    @Test
    fun 取り消された警報は出し直さない() {
        val cancelled = eewStep(emptyMap(), notice(EewState.Cancelled), playing).alerts
        val late = eewStep(cancelled, notice(), playing)
        assertFalse(late.sound)
        assertNull(late.tune)
        assertEquals(EewState.Cancelled, late.alerts.getValue("eew:1").state)
    }

    @Test
    fun 送り直しは文だけ() {
        // 持っていない tag は、発表の時刻を添えて出す。鳴らさない・切り替えない。消す時刻は発表から数える
        val replayed = eewStep(emptyMap(), notice(replay = true, tune = false, reason = "stale"), playing)
        assertFalse(replayed.sound)
        assertNull(replayed.tune)
        val held = replayed.alerts.getValue("eew:1")
        assertTrue(held.replayed)
        assertNull(held.reason)
        assertEquals(eewInstant("2027-01-15T07:59:00.000Z"), held.received)
        // 持っている警報は、取消のときだけ取消の文に替える
        val live = eewStep(emptyMap(), notice(), playing).alerts
        assertEquals(live, eewStep(live, notice(replay = true), playing).alerts)
        assertEquals(EewState.Cancelled, eewStep(live, notice(EewState.Cancelled, replay = true), playing).alerts.getValue("eew:1").state)
        // 送り直しのあとに本物の続報が来ても、持っている tag なので鳴らさない
        assertFalse(eewStep(replayed.alerts, notice(), playing).sound)
    }

    @Test
    fun 発表が先の時刻の送り直しは受けた時刻から数える() {
        // 端末の時計が遅れていても、10 分より長く出し続けない
        val future = notice(replay = true).copy(at = "2027-01-15T09:00:00.000Z")
        assertEquals(now, eewStep(emptyMap(), future, playing).alerts.getValue("eew:1").received)
    }

    @Test
    fun まとめて閉じる() {
        val two = eewStep(eewStep(emptyMap(), notice(tag = "eew:1"), playing).alerts, notice(tag = "eew:2"), playing).alerts
        assertTrue(shownEew(closeEew(two, now), now).isEmpty())
    }

    @Test
    fun 受けてから10分で消える() {
        val alerts = eewStep(emptyMap(), notice(), playing).alerts
        assertEquals(1, shownEew(alerts, now + EEW_KEEP_MS - 1).size)
        assertTrue(shownEew(alerts, now + EEW_KEEP_MS).isEmpty())
        // 消えた tag の警報は初めてとして扱う
        assertTrue(eewStep(alerts, notice(), playing.copy(now = now + EEW_KEEP_MS)).sound)
    }

    @Test
    fun 元に戻すは切り替えたときだけ() {
        val back = EewBack.Watch(1, 42_000)
        val tuned = eewStep(emptyMap(), notice(), playing).alerts
        // 戻る先を持つまでは出さない
        assertNull(undoableEew(tuned, now))
        val withBack = tuned.mapValues { it.value.copy(back = back) }
        assertEquals("eew:1", undoableEew(withBack, now))
        // 押したら消える (文は出したまま)
        val settled = settleEew(withBack, "eew:1")
        assertNull(undoableEew(settled, now))
        assertEquals(1, shownEew(settled, now).size)
        // 切り替えていない警報には出さない
        val refused = eewStep(emptyMap(), notice(tune = false), playing).alerts
        assertNull(undoableEew(refused, now))
    }

    @Test
    fun 出す順は受けた順() {
        val first = eewStep(emptyMap(), notice(tag = "eew:1"), playing).alerts
        val second = eewStep(first, notice(tag = "eew:2"), playing.copy(now = now + 1)).alerts
        assertEquals(listOf("eew:1", "eew:2"), shownEew(second, now + 1).map { it.first })
    }

    @Test
    fun 理由の文() {
        assertEquals("発表から時間がたっているため、局を切り替えませんでした", eewReasonLine("stale"))
        assertNull(eewReasonLine("repeat"))
        assertNull(eewReasonLine("unmatched"))
        assertNull(eewReasonLine(null))
    }

    @Test
    fun 発表の時刻() {
        assertEquals(1_796_094_000_000L, eewInstant("2026-12-01T03:00:00.000Z"))
        assertEquals(1_796_094_000_000L, eewInstant("2026-12-01T12:00:00+09:00"))
        assertNull(eewInstant("きのう"))
        assertEquals("12:00 の発表", eewAnnounced("2026-12-01T03:00:00.000Z", TimeZone.getTimeZone("Asia/Tokyo")))
        assertNull(eewAnnounced(""))
    }

    @Test
    fun 音は1秒ほどの4つの音() {
        val pcm = eewTonePcm()
        assertEquals(0.97, pcm.size.toDouble() / EEW_TONE_RATE, 0.01)
        // 鳴らし始める前と、音と音の間は無音
        assertTrue(pcm.take(EEW_TONE_RATE / 100).all { it.toInt() == 0 })
        assertTrue(pcm.slice((EEW_TONE_RATE * 0.23).toInt() until (EEW_TONE_RATE * 0.26).toInt()).all { it.toInt() == 0 })
        // 大きさは上限の 4 分の 1 まで
        assertEquals(Short.MAX_VALUE * 0.25, pcm.maxOf { it.toDouble() }, 1.0)
    }
}
