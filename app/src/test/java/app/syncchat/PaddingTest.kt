package app.syncchat

import app.syncchat.data.Padding
import app.syncchat.data.timerLabel
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class PaddingTest {
    @Test fun roundTrip() {
        for (n in listOf(0, 1, 159, 160, 161, 1000)) {
            val b = ByteArray(n) { (it % 251 + 1).toByte() }
            val padded = Padding.pad(b)
            assertEquals(0, padded.size % 160)
            assertArrayEquals(b, Padding.unpad(padded))
        }
    }

    @Test fun trailingZerosSurvive() {
        val b = byteArrayOf(1, 0, 0)
        assertArrayEquals(b, Padding.unpad(Padding.pad(b)))
    }

    @Test fun timerLabels() {
        assertEquals("Off", timerLabel(0))
        assertEquals("30s", timerLabel(30))
        assertEquals("5 min", timerLabel(300))
        assertEquals("1 h", timerLabel(3600))
        assertEquals("1 day", timerLabel(86400))
        assertEquals("1 week", timerLabel(604800))
    }
}
