package com.exporeminder.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

/** 鏡射 exhibitions.json 的展覽資料(schemaVersion 1)。 */
@Entity(tableName = "exhibition")
data class ExhibitionEntity(
    @PrimaryKey val id: String,          // "{source}:{sourceId}"
    val source: String,                  // moc | twtc | udn
    val title: String,
    val startDate: String,               // ISO yyyy-MM-dd
    val endDate: String,
    val venueName: String,
    val address: String,
    val city: String,
    val organizer: String,
    val category: String,
    val priceText: String,
    val onSales: String,                 // Y | N | UNKNOWN
    val saleStartAt: String?,            // 開賣時間 ISO "2026-08-08T12:00",目前僅 udn 有
    val saleStartText: String?,          // 開賣時間原始字串(來源格式對不上時的保底)
    val openTime: String?,               // 每日開館 "09:00",目前僅 moc 有
    val closeTime: String?,              // 每日閉館 "17:00"
    val lat: Double?,                    // 場地座標(距離排序用)
    val lng: Double?,
    val ticketUrl: String,
    val officialUrl: String,
    val imageUrl: String,
    val descriptionShort: String,
    val removedAt: String?,              // 來源已移除的標記,提醒續用最後已知日期
    // 閉展日只是登錄上的佔位值(文化部年度登錄的 12/31、常設展)。true 時不發閉展提醒、
    // 不顯示閉展倒數。DB v5 新增;舊資料與舊版爬蟲的 JSON 沒有這欄,一律當 false。
    @ColumnInfo(defaultValue = "0")
    val endDateProvisional: Boolean = false,
)

@Entity(tableName = "follow")
data class FollowEntity(
    @PrimaryKey val exhibitionId: String,
    val followedAt: String,
    @ColumnInfo(defaultValue = "0")
    val muted: Boolean = false,          // 靜音:仍追蹤但不發任何提醒
)

/**
 * 已發送提醒的帳本,防重複 + 判斷補發。
 * refKey 規則:R1/R3=展覽id(R3 另帶事件簽名)、R2_*=「id:當時endDate」(改期自動產生新 key 可重發)、
 * R0=「id:當時startDate」、R4=ISO 週(如 2026-W32)。
 *
 * 帳本裡也會有「被取代」的紀錄:同一天同一檔展有更緊急的規則送出時,當天也命中、
 * 但優先序較低的規則一併記帳(例如兩天的展最後一天送了 R2_LAST,R1 就不該在之後補發)。
 *
 * ruleKey 務必「與使用者設定值無關」:去重鍵是 (ruleKey, refKey),把天數之類的設定塞進
 * ruleKey 會讓每次調整設定都產生一組全新的鍵,已發過的提醒會再發一輪。
 * 因此 R2 用的是固定的 R2_FIRST / R2_SECOND,不含天數。
 */
@Entity(tableName = "notification_log", primaryKeys = ["ruleKey", "refKey"])
data class NotificationLogEntity(
    val ruleKey: String,
    val refKey: String,
    val firedAt: String,
)

/** 跨源「可能同檔」建議連結(scraper 產出,只建議不合併)。 */
@Entity(tableName = "suggested_link", primaryKeys = ["idA", "idB"])
data class SuggestedLinkEntity(
    val idA: String,
    val idB: String,
    val confidence: Double,
)
