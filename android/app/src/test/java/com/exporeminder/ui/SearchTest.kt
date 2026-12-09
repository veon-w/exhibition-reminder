package com.exporeminder.ui

import com.exporeminder.data.db.ExhibitionEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchTest {

    private fun ex(title: String, city: String = "", venue: String = "", organizer: String = "") =
        ExhibitionEntity(
            id = "moc:x", source = "moc", title = title,
            startDate = "2026-12-01", endDate = "2026-12-31",
            venueName = venue, address = "", city = city, organizer = organizer, category = "",
            priceText = "", onSales = "UNKNOWN", saleStartAt = null, saleStartText = null,
            openTime = null, closeTime = null, lat = null, lng = null,
            ticketUrl = "", officialUrl = "", imageUrl = "", descriptionShort = "", removedAt = null,
        )

    @Test
    fun `臺台互通_全形轉半形_大小寫不分`() {
        assertEquals("台北", normalizeForSearch("臺北"))
        assertEquals("cwt-74", normalizeForSearch("ＣＷＴ－７４"))
        assertEquals("abc", normalizeForSearch("ABC"))
    }

    @Test
    fun `前後空白不影響_全形空白也能分詞`() {
        assertEquals(listOf("台北"), searchTokens("  台北 "))
        assertEquals(listOf("台北", "動漫"), searchTokens("台北　動漫"))
        assertEquals(emptyList<String>(), searchTokens("   "))
    }

    @Test
    fun `搜台北找得到只寫臺北市的展`() {
        // 縣市欄位一律寫「臺」:以前搜「台北」只找得到標題剛好寫「台」的
        assertTrue(matchesSearch(ex("某某特展", city = "臺北市"), searchTokens("台北")))
        assertTrue(matchesSearch(ex("2026臺中動漫節"), searchTokens("台中")))
        assertFalse(matchesSearch(ex("某某特展", city = "臺北市"), searchTokens("台中")))
    }

    @Test
    fun `多個關鍵字要全部符合_也搜主辦`() {
        val e = ex("寵物用品展", city = "臺北市", venue = "南港展覽館1館", organizer = "展昭國際")
        assertTrue(matchesSearch(e, searchTokens("台北 寵物")))
        assertTrue(matchesSearch(e, searchTokens("展昭")))
        assertFalse(matchesSearch(e, searchTokens("台北 動漫")))
        assertTrue(matchesSearch(e, emptyList()))
    }

    @Test
    fun `注音組字中不篩選`() {
        assertTrue(isBopomofoComposition("ㄊㄞˊ"))
        assertTrue(isBopomofoComposition("ㄅ"))
        assertFalse(isBopomofoComposition("台"))
        assertFalse(isBopomofoComposition("cwt"))
    }
}
