import com.frpdock.core.FrpcLog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** frpc 日志清洗：ANSI 颜色、frpc 自带 UTC 时间戳。 */
class FrpcLogTest {

    private val esc = "\u001B"

    @Test
    fun `strips ansi color sequences`() {
        val raw = "$esc[0m$esc[1;31m2026-12-02 01:44:47.594 [E] [ace3] connect to local service error"
        val plain = FrpcLog.plain(raw)
        assertEquals("[E] [ace3] connect to local service error", plain)
        assertFalse(plain.contains(esc))
        assertFalse(plain.contains("[1;31m"))
    }

    @Test
    fun `strips frpc own utc timestamp`() {
        val raw = "2026-12-02 01:44:47.594 [I] [uyz] start proxy success"
        assertEquals("[I] [uyz] start proxy success", FrpcLog.plain(raw))
    }

    @Test
    fun `leaves lines without prefix or color untouched`() {
        val raw = "[I] login to server success"
        assertEquals(raw, FrpcLog.plain(raw))
    }

    @Test
    fun `only strips a leading timestamp`() {
        // 行中间的日期不能被吃掉（比如日志正文里出现的时间）
        val raw = "[I] reloaded at 2026-12-02 01:44:47.594 ok"
        assertEquals(raw, FrpcLog.plain(raw))
    }
}
