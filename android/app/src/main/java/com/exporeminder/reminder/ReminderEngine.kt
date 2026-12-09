package com.exporeminder.reminder

import com.exporeminder.data.db.ExhibitionEntity
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.time.temporal.WeekFields

/**
 * 提醒引擎:每日評估制。
 * 每天同步後對「追蹤中」的展覽全量評估,該發而帳本(NotificationLog)沒記錄的就發。
 * 手機關機錯過的,只要還在規則的有效窗口內就會補發;窗口外不補(避免連環轟炸)。
 *
 * 日期規則(S=開展日、E=閉展日、T=今天、D=E−S+1 天、W1/W2=兩段閉展天數):
 * - R0 開展前:1 ≤ S−T ≤ preOpenDays(0 = 關閉)
 * - R1 開展了:S ≤ T ≤ min(S+2, E) —— 錯過最多補 2 天,但**絕不在閉展後**才說開展
 * - R2_FIRST:已開展、剩 (W2, W1] 天,且這段窗口在 R1 窗口之後(S+2 < E−W1)
 * - R2_SECOND:已開展、剩 [1, W2] 天,且 S+2 < E−W2
 * - R2_LAST:今天就是最後一天(T == E),展期至少兩天
 * 「已開展」與「窗口在 R1 之後」兩個條件,是為了短期活動(同人場、演唱會、商展):
 * 以前兩天的活動會在開展前兩天收到「快結束了」、結束後才收到「開展了」。
 * 閉展日只是登錄佔位值的展(endDateProvisional,例如文化部年度登錄的 12/31)不發任何 R2。
 *
 * 選擇方式:先濾掉帳本已有的規則,再依優先序 R2_LAST > R2_SECOND > R1 > R2_FIRST > R0
 * 挑一條;同一檔展同一次評估最多發一則日期提醒。當天也命中、優先序較低的規則
 * 會隨著送出的那則一起記帳(supersedes),之後不會再補發 —— 例如最後一天送了
 * R2_LAST,當天稍晚的評估就不能再補一則「開展了」。
 * 開賣(R3)是事件驅動,獨立發送。
 *
 * 兩個閉展門檻會在這裡強制排序(大的 = 第一次提醒,小的 = 第二次)。
 * 順序顛倒的話第二段的 `(second+1)..first` 會是空區間,第一次提醒會靜默消失;
 * 設成同一個值也會。使用者的設定畫面不該是唯一防線。
 */
class ReminderEngine(
    closingFirstDays: Long = 14,
    closingSecondDays: Long = 3,
    private val saleNoticeDays: Long = 3,
    preOpenDays: Long = 1,
) {
    // max/min 讓「順序」不可能出錯;相等時 max == min,第二段視窗為空(合理退化,不炸)
    private val closingFirstDays = maxOf(closingFirstDays, closingSecondDays)
    private val closingSecondDays = minOf(closingFirstDays, closingSecondDays)
    private val preOpenDays = preOpenDays.coerceAtLeast(0)

    companion object {
        /** 允許發日期類提醒(R0、R1、R2 系列、R5)與週摘要(R4)的時段:台北時間 08:00–21:59。 */
        const val ALLOWED_FROM_HOUR = 8
        const val ALLOWED_UNTIL_HOUR = 22   // 不含

        /**
         * 安靜時段(22:00–07:59)。這段時間日期類提醒先不發、也不記帳,
         * 留給下一次評估(通常是 09:00 的鬧鐘)。開賣事件(R3)不能延後,照發但不出聲。
         */
        fun isQuietTime(t: LocalTime): Boolean =
            t.hour < ALLOWED_FROM_HOUR || t.hour >= ALLOWED_UNTIL_HOUR

        /** 日期規則的優先序(高 → 低)。 */
        val DATE_RULE_PRIORITY = listOf("R2_LAST", "R2_SECOND", "R1", "R2_FIRST", "R0")
    }

    data class Candidate(
        val ruleKey: String,
        val refKey: String,
        val exhibitionId: String?,   // R4 週摘要為 null
        val title: String,
        val message: String,
        val urgency: Int,            // 數字越小越緊急(顯示用)
        val silent: Boolean = false, // 安靜時段送出的開賣事件:照發,但不響
        val ticketUrl: String? = null, // 開賣事件的購票頁(通知加「購票頁」按鈕)
        // 送出這則時一併記帳的 (ruleKey, refKey):當天也命中但優先序較低、之後不該再補發的規則
        val supersedes: List<Pair<String, String>> = emptyList(),
    )

    /** 開賣事件,由同步時的快照 diff 產生。 */
    data class SaleEvent(
        val exhibition: ExhibitionEntity,
        val signature: String,        // 事件簽名,進 refKey 防重發:onsale / link:{udnId}
        val ticketUrl: String,
        val viaTitle: String? = null, // 經 suggestedLink 觸發時,udn 那側的展名
        val saleTimeText: String? = null, // udn 那側尚未開賣時的開賣時間(MM/dd HH:mm)
    )

    /**
     * @param alreadySent 帳本查詢:這條 (ruleKey, refKey) 是否已經發過(或已被取代)。
     * @param quiet 是否在安靜時段:是的話只回開賣事件(標成 silent),其餘延後。
     */
    fun evaluate(
        today: LocalDate,
        followed: List<ExhibitionEntity>,
        saleEvents: List<SaleEvent>,
        alreadySent: (ruleKey: String, refKey: String) -> Boolean = { _, _ -> false },
        quiet: Boolean = false,
    ): List<Candidate> {
        val sales = saleEvents.map { ev ->
            Candidate(
                ruleKey = "R3",
                refKey = "${ev.exhibition.id}:${ev.signature}",
                exhibitionId = ev.exhibition.id,
                title = "開賣了:${ev.exhibition.title}",
                message = when {
                    ev.viaTitle != null && ev.saleTimeText != null ->
                        "udn 售票網出現同名檔期「${ev.viaTitle}」,${ev.saleTimeText} 開賣"
                    ev.viaTitle != null ->
                        "udn 售票網出現同名檔期「${ev.viaTitle}」,點「購票頁」看看"
                    else -> "這檔展開始售票了,點「購票頁」看看"
                },
                urgency = 0,
                silent = quiet,
                ticketUrl = ev.ticketUrl.ifEmpty { null },
            )
        }.filterNot { alreadySent(it.ruleKey, it.refKey) }
        if (quiet) return sales

        val saleNotices = followed.mapNotNull { saleNotice(today, it) }
            .filterNot { alreadySent(it.ruleKey, it.refKey) }
        val dateRules = followed.mapNotNull { pickDateRule(today, it, alreadySent) }
        val weekly = weeklyDigest(today, followed)?.takeUnless { alreadySent(it.ruleKey, it.refKey) }
        return sales + saleNotices + dateRules + listOfNotNull(weekly)
    }

    /**
     * R5 即將開賣:開賣日前 saleNoticeDays 天內發一次(單發;開賣當天 R3 會再響一次)。
     * refKey 帶開賣時間,主辦改開賣時間會自動重發。開賣時間已過不發(R3 的事)。
     */
    private fun saleNotice(today: LocalDate, ex: ExhibitionEntity): Candidate? {
        val saleAt = ex.saleStartAt ?: return null
        val dt = try {
            LocalDateTime.parse(saleAt)
        } catch (_: Exception) {
            return null
        }
        val daysUntil = ChronoUnit.DAYS.between(today, dt.toLocalDate())
        if (daysUntil !in 0..saleNoticeDays) return null
        val timeText = dt.format(DateTimeFormatter.ofPattern("MM/dd HH:mm"))
        val message = if (daysUntil == 0L) "今天 ${dt.format(DateTimeFormatter.ofPattern("HH:mm"))} 開賣,準備搶票!"
        else "$daysUntil 天後開賣($timeText)"
        return Candidate(
            ruleKey = "R5",
            refKey = "${ex.id}:$saleAt",
            exhibitionId = ex.id,
            title = "即將開賣:${ex.title}",
            message = message,
            urgency = 0,
        )
    }

    /** 先濾掉帳本已有的,再挑優先序最高的一條;當天也命中的低優先規則隨它一起記帳。 */
    private fun pickDateRule(
        today: LocalDate,
        ex: ExhibitionEntity,
        alreadySent: (String, String) -> Boolean,
    ): Candidate? {
        val unsent = dateRuleCandidates(today, ex).filterNot { alreadySent(it.ruleKey, it.refKey) }
        val chosen = unsent.firstOrNull() ?: return null
        return chosen.copy(supersedes = unsent.drop(1).map { it.ruleKey to it.refKey })
    }

    /** 這檔展今天命中的所有日期規則,依優先序排好(高 → 低)。 */
    internal fun dateRuleCandidates(today: LocalDate, ex: ExhibitionEntity): List<Candidate> {
        val start = parse(ex.startDate) ?: return emptyList()
        val end = parse(ex.endDate) ?: return emptyList()
        if (end.isBefore(start) || today.isAfter(end)) return emptyList()

        val daysLeft = ChronoUnit.DAYS.between(today, end)
        val daysToStart = ChronoUnit.DAYS.between(today, start)
        val duration = ChronoUnit.DAYS.between(start, end) + 1
        val started = !today.isBefore(start)
        val provisional = ex.endDateProvisional
        val where = ex.venueName.ifEmpty { ex.city }
        val removedHint = if (ex.removedAt != null) "(此展已從來源移除,日期為最後已知資訊)" else ""
        val r1LastDay = minOf(start.plusDays(2), end)
        val out = mutableListOf<Candidate>()

        // R2_LAST:最後一天(一天的活動由 R1 的「今天舉辦」負責)
        if (!provisional && today == end && duration >= 2) {
            val closeHint = ex.closeTime?.takeIf { it.isNotEmpty() }?.let { ",開放至 $it" } ?: ""
            out += Candidate(
                ruleKey = "R2_LAST",
                refKey = "${ex.id}:${ex.endDate}",
                exhibitionId = ex.id,
                title = "今天最後一天:${ex.title}",
                message = "今天最後一天$closeHint${placeSuffix(where)}$removedHint",
                urgency = 0,
            )
        }
        // R2_SECOND:剩 [1, W2] 天。窗口必須在 R1 窗口之後,短期活動不會收到「快結束了」
        if (!provisional && started && daysLeft in 1..closingSecondDays &&
            start.plusDays(2).isBefore(end.minusDays(closingSecondDays))
        ) {
            out += Candidate(
                // ruleKey 刻意「不含」天數:帳本用 (ruleKey, refKey) 去重,把天數寫進來
                // 會讓使用者每次調整設定就產生一組全新的 key,已發過的提醒會再發一輪。
                ruleKey = "R2_SECOND",
                refKey = "${ex.id}:${ex.endDate}",
                exhibitionId = ex.id,
                title = "快結束了:${ex.title}",
                message = "只剩 $daysLeft 天(${ex.endDate} 閉展)$removedHint",
                urgency = 1,
            )
        }
        // R1 開展:today ∈ [start, min(start+2, end)],錯過最多補 2 天
        if (started && !today.isAfter(r1LastDay)) {
            val oneDay = duration == 1L
            out += Candidate(
                ruleKey = "R1",
                refKey = ex.id,
                exhibitionId = ex.id,
                title = (if (oneDay) "今天舉辦:" else "開展了:") + ex.title,
                message = when {
                    oneDay -> "只有今天(${ex.startDate})${placeSuffix(where)}"
                    provisional -> "${ex.startDate} 起在${where.ifEmpty { "展場" }}展出(長期展)"
                    else -> "${ex.startDate} 起在${where.ifEmpty { "展場" }}展出,展到 ${ex.endDate}"
                } + removedHint,
                urgency = 2,
            )
        }
        // R2_FIRST:剩 (W2, W1] 天,同樣要在 R1 窗口之後才有意義
        if (!provisional && started && daysLeft in (closingSecondDays + 1)..closingFirstDays &&
            start.plusDays(2).isBefore(end.minusDays(closingFirstDays))
        ) {
            out += Candidate(
                ruleKey = "R2_FIRST",
                refKey = "${ex.id}:${ex.endDate}",
                exhibitionId = ex.id,
                title = "別忘了:${ex.title}",
                message = "剩 $daysLeft 天(${ex.endDate} 閉展)$removedHint",
                urgency = 3,
            )
        }
        // R0 開展前:還沒開展、距開展 1..preOpenDays 天
        if (daysToStart in 1..preOpenDays) {
            val period = if (duration == 1L) ex.startDate else "${ex.startDate} ~ ${ex.endDate}"
            out += Candidate(
                ruleKey = "R0",
                refKey = "${ex.id}:${ex.startDate}",
                exhibitionId = ex.id,
                title = (if (daysToStart == 1L) "明天開始:" else "$daysToStart 天後開始:") + ex.title,
                message = "$period${placeSuffix(where)}$removedHint",
                urgency = 4,
            )
        }
        return out.sortedBy { DATE_RULE_PRIORITY.indexOf(it.ruleKey) }
    }

    private fun placeSuffix(where: String) = if (where.isEmpty()) "" else "·$where"

    /**
     * R4:每週日彙總。refKey = ISO 週,同一週只發一次。
     * 「7 天內開展」= [今天, 今天+7);「兩週內閉展」不含閉展日只是佔位值的長期展。
     */
    private fun weeklyDigest(today: LocalDate, followed: List<ExhibitionEntity>): Candidate? {
        if (today.dayOfWeek != DayOfWeek.SUNDAY) return null
        val wf = WeekFields.ISO
        val weekEnd = today.plusDays(7)
        val opening = followed.filter { ex ->
            parse(ex.startDate)?.let { !it.isBefore(today) && it.isBefore(weekEnd) } == true
        }
        val closing = followed.filter { ex ->
            !ex.endDateProvisional && parse(ex.endDate)?.let {
                ChronoUnit.DAYS.between(today, it) in 0..13
            } == true
        }
        if (opening.isEmpty() && closing.isEmpty()) return null
        val parts = mutableListOf<String>()
        if (opening.isNotEmpty()) parts += "7 天內開展 ${opening.size} 檔:" +
            opening.joinToString("、") { it.title }
        if (closing.isNotEmpty()) parts += "兩週內閉展 ${closing.size} 檔:" +
            closing.joinToString("、") { it.title }
        val week = "%d-W%02d".format(
            today.get(wf.weekBasedYear()), today.get(wf.weekOfWeekBasedYear()))
        return Candidate(
            ruleKey = "R4",
            refKey = week,
            exhibitionId = null,
            title = "本週展覽摘要",
            message = parts.joinToString(";"),
            urgency = 9,
        )
    }

    private fun parse(s: String): LocalDate? = try {
        LocalDate.parse(s)
    } catch (_: Exception) {
        null
    }
}
