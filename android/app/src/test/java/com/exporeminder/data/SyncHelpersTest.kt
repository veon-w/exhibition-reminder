package com.exporeminder.data

import com.exporeminder.ui.screens.humanizeSourceStatus
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import kotlinx.serialization.SerializationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncHelpersTest {

    @Test
    fun `app-version_json和資料檔在同一個目錄`() {
        assertEquals(
            "https://raw.githubusercontent.com/u/r/main/data/app-version.json",
            appVersionUrl("https://raw.githubusercontent.com/u/r/main/data/exhibitions.json"),
        )
        assertEquals("http://10.0.2.2:8000/app-version.json", appVersionUrl("http://10.0.2.2:8000/exhibitions.json"))
        assertNull(appVersionUrl(""))
        assertNull(appVersionUrl("https://example.com"))
        assertNull(appVersionUrl("not a url/exhibitions.json"))
    }

    @Test
    fun `同步錯誤翻成中文`() {
        // 沒網路和網址主機名打錯分不出來,文案兩種都要講到
        val unknownHost = friendlySyncError(UnknownHostException("raw.githubusercontent.com"))
        assertTrue(unknownHost.contains("沒有網路") && unknownHost.contains("網址"))
        assertEquals("連不上資料伺服器,請確認網路", friendlySyncError(java.net.ConnectException("refused")))
        assertEquals("連線逾時", friendlySyncError(SocketTimeoutException("timeout")))
        assertTrue(friendlySyncError(HttpStatusException(404)).contains("404"))
        assertEquals(SyncRepository.ERR_SCHEMA, friendlySyncError(UnsupportedSchemaException(2)))
        assertEquals("資料格式無法解析", friendlySyncError(SerializationException("bad")))
    }

    @Test
    fun `來源狀態顯示成看得懂的文字`() {
        assertEquals(
            "文化部 正常・世貿/南港 這次沒抓到(沿用前一次)",
            humanizeSourceStatus("moc=ok, twtc=stale"),
        )
    }
}
