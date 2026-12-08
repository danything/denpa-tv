package io.github.danything.denpatv

import io.github.danything.denpatv.data.DenpaVersion
import io.github.danything.denpatv.data.MIN_DENPA
import io.github.danything.denpatv.data.MIN_GUIDE
import io.github.danything.denpatv.data.MIN_JIKKYO
import io.github.danything.denpatv.data.denpaTooOld
import io.github.danything.denpatv.data.guideTooOld
import io.github.danything.denpatv.data.guideTooOldMessage
import io.github.danything.denpatv.data.jikkyoTooOld
import io.github.danything.denpatv.data.jikkyoTooOldMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DenpaVersionTest {
    @Test
    fun タグを読む() {
        assertEquals(DenpaVersion(1, 44, 0), DenpaVersion.parse("v1.44.0"))
        // 昔のタグには v が無いものもある (1.23.1)
        assertEquals(DenpaVersion(1, 23, 1), DenpaVersion.parse("1.23.1"))
        assertEquals(DenpaVersion(2, 0, 0), DenpaVersion.parse("v2.0.0-rc.1"))
        assertNull(DenpaVersion.parse("dev"))
        assertNull(DenpaVersion.parse("main"))
        assertNull(DenpaVersion.parse("v1.44"))
    }

    @Test
    fun 数で比べる() {
        assertTrue(DenpaVersion(1, 10, 0) > DenpaVersion(1, 9, 9))
        assertTrue(DenpaVersion(2, 0, 0) > DenpaVersion(1, 99, 99))
        assertTrue(DenpaVersion(1, 40, 1) > DenpaVersion(1, 40, 0))
        assertEquals("v2.29.0", MIN_DENPA.toString())
    }

    @Test
    fun 古すぎれば要るバージョンと今のバージョンを言う() {
        assertEquals("denpa v2.29.0 以上が必要です (いまは v2.28.0)", denpaTooOld("v2.28.0"))
        assertEquals("denpa v2.29.0 以上が必要です (いまは v1.23.1)", denpaTooOld("1.23.1"))
        // バージョンを返さないとても古い denpa
        assertEquals("denpa v2.29.0 以上が必要です", denpaTooOld(null))
        assertNull(denpaTooOld("v2.29.0"))
        assertNull(denpaTooOld("v2.30.2"))
        assertNull(denpaTooOld("v3.0.0"))
        // 手元・develop の dev や読めないタグは分からないので言わない
        assertNull(denpaTooOld("dev"))
        assertNull(denpaTooOld("something"))
    }

    /** 番組表だけは v2.33.0 から。dev と読めないバージョンは確かめない (API を呼んで 404 なら同じ文) */
    @Test
    fun 番組表に要るバージョン() {
        assertEquals("v2.33.0", MIN_GUIDE.toString())
        assertEquals("番組表には denpa v2.33.0 以上が必要です (いまは v2.32.1)", guideTooOld("v2.32.1"))
        assertNull(guideTooOld("v2.33.0"))
        assertNull(guideTooOld("dev"))
        assertNull(guideTooOld(null))
        assertEquals("番組表には denpa v2.33.0 以上が必要です (いまは dev)", guideTooOldMessage("dev"))
        assertEquals("番組表には denpa v2.33.0 以上が必要です", guideTooOldMessage(null))
    }

    /** 実況のコメントは v2.64.0 から (受け口がこのバージョンから)。dev と読めないバージョンは確かめない (受け口を呼んで 404 なら同じ文) */
    @Test
    fun 実況に要るバージョン() {
        assertEquals("v2.64.0", MIN_JIKKYO.toString())
        assertTrue(jikkyoTooOld("v2.63.0"))
        assertFalse(jikkyoTooOld("v2.64.0"))
        assertFalse(jikkyoTooOld("dev"))
        assertFalse(jikkyoTooOld(null))
        assertEquals("実況には denpa v2.64.0 以上が必要です (いまは v2.63.0)", jikkyoTooOldMessage("v2.63.0"))
        assertEquals("実況には denpa v2.64.0 以上が必要です", jikkyoTooOldMessage(null))
    }
}
