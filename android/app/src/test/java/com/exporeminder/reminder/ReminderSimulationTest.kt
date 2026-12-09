package com.exporeminder.reminder

import com.exporeminder.data.db.ExhibitionEntity
import java.time.LocalDate
import java.time.LocalTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 逐日模擬 + 記憶體帳本。舊測試都只評估單一天,所以抓不到「兩天的活動在開展前兩天收到
 * 『快結束了』、結束後才收到『開展了』」這類跨多天的錯誤。
 * 每天跑 3 次(模擬 09:00 鬧鐘、週期任務、使用者手動同步),驗證同一天不會補發被取代的規則。
 */
class ReminderSimulationTest {

    private val engine = ReminderEngine(closingFirstDays = 14, closingSecondDays = 3, preOpenDays = 1)

    private fun ex(
        start: String,
        end: String,
        id: String = "cwt:170",
        provisional: Boolean = false,
    ) = ExhibitionEntity(
        id = id, source = id.substringBefore(":"), title = "展$id",
        startDate = start, endDate = end,
        venueName = "台大綜合體育館", address = "", city = "臺北市", organizer = "", category = "",
        priceText = "", onSales = "UNKNOWN", saleStartAt = null, saleStartText = null,
        openTime = "10:00", closeTime = "17:00", lat = null, lng = null,
        ticketUrl = "", officialUrl = "", imageUrl = "", descriptionShort = "", removedAt = null,
        endDateProvisional = provisional,
    )

    /** 回傳 "yyyy-MM-dd 規則" 的序列(不含週摘要 R4)。 */
    private fun simulate(
        exhibition: ExhibitionEntity,
        from: String,
        to: String,
        engine: ReminderEngine = this.engine,
        ledger: MutableSet<Pair<String, String>> = HashSet(),
        runsPerDay: Int = 3,
    ): List<String> {
        val fired = mutableListOf<String>()
        var day = LocalDate.parse(from)
        val last = LocalDate.parse(to)
        while (!day.isAfter(last)) {
            repeat(runsPerDay) {
                val out = engine.evaluate(day, listOf(exhibition), emptyList(),
                    alreadySent = { r, k -> (r to k) in ledger })
                // 同一檔展一次評估最多一則日期提醒
                assertTrue("一次評估發了多則日期提醒:$out", out.count { it.ruleKey != "R4" } <= 1)
                for (c in out) {
                    if (!ledger.add(c.ruleKey to c.refKey)) continue
                    ledger += c.supersedes
                    if (c.ruleKey != "R4") fired += "$day ${c.ruleKey}"
                }
            }
            day = day.plusDays(1)
        }
        return fired
    }

    @Test
    fun `一天的活動_前一天明天開始_當天今天舉辦`() {
        val e = ex(start = "2026-12-12", end = "2026-12-12")
        assertEquals(listOf("2026-12-11 R0", "2026-12-12 R1"), simulate(e, "2026-11-20", "2026-12-20"))
        val r1 = engine.evaluate(LocalDate.parse("2026-12-12"), listOf(e), emptyList()).single()
        assertTrue(r1.title.startsWith("今天舉辦"))
        val r0 = engine.evaluate(LocalDate.parse("2026-12-11"), listOf(e), emptyList()).single()
        assertTrue(r0.title.startsWith("明天開始"))
    }

    @Test
    fun `兩天的活動CWT74_開展前一天_開展日_最後一天`() {
        // 正式資料 CWT-74 12/12–13。舊版:11/29「剩14天」、12/10「只剩3天」、活動當天無通知、12/14「開展了」
        val e = ex(start = "2026-12-12", end = "2026-12-13")
        assertEquals(
            listOf("2026-12-11 R0", "2026-12-12 R1", "2026-12-13 R2_LAST"),
            simulate(e, "2026-11-20", "2026-12-20"),
        )
    }

    @Test
    fun `四天的商展_不發剩14天也不發快結束了`() {
        val e = ex(start = "2026-12-10", end = "2026-12-13", id = "twtc:a")
        assertEquals(
            listOf("2026-12-09 R0", "2026-12-10 R1", "2026-12-13 R2_LAST"),
            simulate(e, "2026-11-20", "2026-12-20"),
        )
    }

    @Test
    fun `七天的活動_開展後才有快結束了`() {
        val e = ex(start = "2026-12-07", end = "2026-12-13", id = "moc:w")
        assertEquals(
            listOf("2026-12-06 R0", "2026-12-07 R1", "2026-12-10 R2_SECOND", "2026-12-13 R2_LAST"),
            simulate(e, "2026-11-20", "2026-12-20"),
        )
    }

    @Test
    fun `三十天的展_完整五段`() {
        val e = ex(start = "2026-11-14", end = "2026-12-13", id = "moc:m")
        assertEquals(
            listOf(
                "2026-11-13 R0", "2026-11-14 R1", "2026-11-29 R2_FIRST",
                "2026-12-10 R2_SECOND", "2026-12-13 R2_LAST",
            ),
            simulate(e, "2026-11-01", "2026-12-20"),
        )
    }

    @Test
    fun `閉展日只是佔位值的長期展_完全不發閉展提醒`() {
        // 文化部年度登錄:埃及之王 1/29 開展,登錄迄日 12/31(實際展到隔年 1/10)
        val provisional = ex(start = "2026-01-29", end = "2026-12-31", id = "moc:egypt", provisional = true)
        assertEquals(emptyList<String>(), simulate(provisional, "2026-12-01", "2027-01-05"))
        // 對照:沒有旗標時就是 12/17、12/28、12/31 三則錯誤的閉展提醒
        val dated = provisional.copy(endDateProvisional = false)
        assertEquals(
            listOf("2026-12-17 R2_FIRST", "2026-12-28 R2_SECOND", "2026-12-31 R2_LAST"),
            simulate(dated, "2026-12-01", "2027-01-05"),
        )
    }

    @Test
    fun `長期展開展時仍發開展了`() {
        val e = ex(start = "2026-12-12", end = "2026-12-31", id = "moc:p", provisional = true)
        assertEquals(listOf("2026-12-11 R0", "2026-12-12 R1"), simulate(e, "2026-12-01", "2027-01-05"))
    }

    @Test
    fun `展期中途才追蹤_從當下的窗口補發`() {
        val e = ex(start = "2026-11-14", end = "2026-12-13", id = "moc:m")
        // 12/5 才追蹤:正在「剩 14 天」窗口內 → 補一則,之後照常
        assertEquals(
            listOf("2026-12-05 R2_FIRST", "2026-12-10 R2_SECOND", "2026-12-13 R2_LAST"),
            simulate(e, "2026-12-05", "2026-12-20"),
        )
    }

    @Test
    fun `兩天活動最後一天才追蹤_只發最後一天_當天不再補開展了`() {
        val e = ex(start = "2026-12-12", end = "2026-12-13")
        val ledger = HashSet<Pair<String, String>>()
        assertEquals(listOf("2026-12-13 R2_LAST"), simulate(e, "2026-12-13", "2026-12-20", ledger = ledger))
        // R1 被 R2_LAST 取代並記帳
        assertTrue(("R1" to "cwt:170") in ledger)
    }

    @Test
    fun `活動結束後絕不發開展了`() {
        val e = ex(start = "2026-12-12", end = "2026-12-13")
        assertTrue(engine.evaluate(LocalDate.parse("2026-12-14"), listOf(e), emptyList()).isEmpty())
    }

    @Test
    fun `舊版帳本相容_已發過的R2_SECOND不影響新規則`() {
        // v1.1 在 12/10 對 CWT-74 發過「只剩3天」:帳本裡有 R2_SECOND/cwt:170:2026-12-13
        val e = ex(start = "2026-12-12", end = "2026-12-13")
        val ledger = hashSetOf("R2_FIRST" to "cwt:170:2026-12-13", "R2_SECOND" to "cwt:170:2026-12-13")
        assertEquals(
            listOf("2026-12-11 R0", "2026-12-12 R1", "2026-12-13 R2_LAST"),
            simulate(e, "2026-12-11", "2026-12-20", ledger = ledger),
        )
    }

    @Test
    fun `開展前天數可調_0是關閉`() {
        val e = ex(start = "2026-12-12", end = "2026-12-13")
        val three = ReminderEngine(14, 3, preOpenDays = 3)
        assertEquals(
            listOf("2026-12-09 R0", "2026-12-12 R1", "2026-12-13 R2_LAST"),
            simulate(e, "2026-12-01", "2026-12-20", engine = three),
        )
        val r0 = three.evaluate(LocalDate.parse("2026-12-09"), listOf(e), emptyList()).single()
        assertTrue(r0.title.startsWith("3 天後開始"))
        val off = ReminderEngine(14, 3, preOpenDays = 0)
        assertEquals(
            listOf("2026-12-12 R1", "2026-12-13 R2_LAST"),
            simulate(e, "2026-12-01", "2026-12-20", engine = off),
        )
    }

    @Test
    fun `改期_閉展日延後會重新提醒新的閉展日`() {
        val ledger = HashSet<Pair<String, String>>()
        val before = ex(start = "2026-11-01", end = "2026-12-13", id = "moc:r")
        simulate(before, "2026-11-01", "2026-12-01", ledger = ledger)          // 已發 R0/R1/R2_FIRST
        val after = before.copy(endDate = "2026-12-27")                        // 延展兩週
        assertEquals(
            listOf("2026-12-13 R2_FIRST", "2026-12-24 R2_SECOND", "2026-12-27 R2_LAST"),
            simulate(after, "2026-12-02", "2026-12-31", ledger = ledger),
        )
    }

    // ---------- 安靜時段 ----------

    @Test
    fun `安靜時段邊界_0800到2159可發`() {
        assertTrue(ReminderEngine.isQuietTime(LocalTime.of(7, 59)))
        assertFalse(ReminderEngine.isQuietTime(LocalTime.of(8, 0)))
        assertFalse(ReminderEngine.isQuietTime(LocalTime.of(21, 59)))
        assertTrue(ReminderEngine.isQuietTime(LocalTime.of(22, 0)))
        assertTrue(ReminderEngine.isQuietTime(LocalTime.of(3, 0)))
    }

    @Test
    fun `安靜時段只發開賣事件且不出聲_日期提醒留到早上`() {
        val today = LocalDate.parse("2026-12-12")   // CWT-74 開展日,R1 該發
        val e = ex(start = "2026-12-12", end = "2026-12-13")
        val withSale = e.copy(saleStartAt = "2026-12-12T12:00")  // R5 也命中
        val sale = ReminderEngine.SaleEvent(withSale, "onsale", "https://tickets.example/x")

        val night = engine.evaluate(today, listOf(withSale), listOf(sale), quiet = true)
        assertEquals(listOf("R3"), night.map { it.ruleKey })
        assertTrue(night.single().silent)
        assertEquals("https://tickets.example/x", night.single().ticketUrl)

        // 夜裡什麼日期提醒都沒記帳 → 早上照發
        val morning = engine.evaluate(today, listOf(withSale), emptyList(), quiet = false)
        assertEquals(setOf("R5", "R1"), morning.map { it.ruleKey }.toSet())
        assertTrue(morning.none { it.silent })
    }

    // ---------- 週摘要 ----------

    @Test
    fun `週摘要_7天內開展_不含已開展與長期展的佔位閉展日`() {
        val sunday = LocalDate.parse("2026-12-20")
        val out = engine.evaluate(
            sunday,
            listOf(
                ex(id = "moc:started", start = "2026-12-19", end = "2027-02-01"),        // 昨天開展 → 不算
                ex(id = "moc:soon", start = "2026-12-26", end = "2027-02-01"),           // 6 天後 → 算
                ex(id = "moc:next", start = "2026-12-27", end = "2027-02-01"),           // 7 天後 → 不算
                ex(id = "moc:annual", start = "2026-01-01", end = "2026-12-31", provisional = true),
            ),
            emptyList(),
        )
        val r4 = out.single { it.ruleKey == "R4" }
        assertTrue(r4.message.contains("moc:soon"))
        assertFalse(r4.message.contains("moc:started"))
        assertFalse(r4.message.contains("moc:next"))
        assertFalse(r4.message.contains("moc:annual"))   // 12/31 只是登錄期限,不是兩週內閉展
    }
}
