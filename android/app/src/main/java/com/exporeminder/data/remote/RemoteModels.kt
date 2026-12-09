package com.exporeminder.data.remote

import com.exporeminder.data.db.ExhibitionEntity
import com.exporeminder.data.db.SuggestedLinkEntity
import kotlinx.serialization.Serializable

/** 只解出 schemaVersion:先確認版本,才去解完整資料(版本不對時錯誤訊息才會正確)。 */
@Serializable
data class RemoteSchemaProbe(val schemaVersion: Int = -1)

/**
 * app-version.json(和 exhibitions.json 放在同一個目錄,由 release.ps1 發佈)。
 * 只有 versionCode 是必填;其他欄位缺了就當空字串。
 */
@Serializable
data class RemoteAppVersion(
    val versionCode: Int,
    val versionName: String = "",
    val url: String = "",
    val notes: String = "",
)

/** exhibitions.json(schemaVersion 1)的傳輸模型。 */
@Serializable
data class RemoteDoc(
    val schemaVersion: Int,
    val generatedAt: String,
    val sourceStatus: Map<String, String> = emptyMap(),
    val exhibitions: List<RemoteExhibition> = emptyList(),
    val suggestedLinks: List<RemoteLink> = emptyList(),
)

@Serializable
data class RemoteExhibition(
    val id: String,
    val source: String,
    val sourceId: String = "",
    val title: String,
    val startDate: String,
    val endDate: String,
    val venueName: String = "",
    val address: String = "",
    val city: String = "",
    val lat: Double? = null,
    val lng: Double? = null,
    val organizer: String = "",
    val category: String = "",
    val priceText: String = "",
    val onSales: String = "UNKNOWN",
    val saleStartAt: String? = null,
    val saleStartText: String = "",
    val openTime: String = "",
    val closeTime: String = "",
    val ticketUrl: String = "",
    val officialUrl: String = "",
    val imageUrl: String = "",
    val descriptionShort: String = "",
    val lastSeenAt: String = "",
    val removedAt: String? = null,
    // 閉展日只是登錄佔位值(文化部年度登錄 12/31、常設展)。舊版爬蟲沒有這欄 → false。
    val endDateProvisional: Boolean = false,
) {
    fun toEntity() = ExhibitionEntity(
        id = id, source = source, title = title,
        startDate = startDate, endDate = endDate,
        venueName = venueName, address = address, city = city,
        organizer = organizer, category = category, priceText = priceText,
        onSales = onSales, saleStartAt = saleStartAt, saleStartText = saleStartText,
        openTime = openTime, closeTime = closeTime, lat = lat, lng = lng,
        ticketUrl = ticketUrl, officialUrl = officialUrl,
        imageUrl = imageUrl, descriptionShort = descriptionShort,
        removedAt = removedAt,
        endDateProvisional = endDateProvisional,
    )
}

@Serializable
data class RemoteLink(val idA: String, val idB: String, val confidence: Double) {
    fun toEntity() = SuggestedLinkEntity(idA, idB, confidence)
}
