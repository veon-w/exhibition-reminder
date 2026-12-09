package com.exporeminder.ui

import com.exporeminder.data.db.ExhibitionEntity
import java.text.Normalizer
import java.util.Locale

/**
 * 搜尋用的正規化:全形→半形(NFKC)、小寫、「臺」→「台」。
 * 縣市欄位一律寫「臺」、展名多半寫「台」,以前搜「台北」只找得到臺北市一半的展。
 */
internal fun normalizeForSearch(s: String): String =
    Normalizer.normalize(s, Normalizer.Form.NFKC).lowercase(Locale.ROOT).replace('臺', '台')

/** 查詢字串拆成關鍵字(空白分隔,含全形空白);前後多打的空白不會讓結果變 0 筆。 */
internal fun searchTokens(query: String): List<String> =
    normalizeForSearch(query).split(Regex("\\s+")).filter { it.isNotEmpty() }

/** 每個關鍵字都要出現在展名/場地/縣市/地址/主辦其中之一(AND)。 */
internal fun matchesSearch(ex: ExhibitionEntity, tokens: List<String>): Boolean {
    if (tokens.isEmpty()) return true
    val haystack = normalizeForSearch(
        listOf(ex.title, ex.venueName, ex.city, ex.address, ex.organizer).joinToString("\u0001")
    )
    return tokens.all { haystack.contains(it) }
}

/**
 * 正在組字的片段是不是注音(還沒選字)。是的話先不拿去篩選 ——
 * 否則清單會隨著每個注音符號在「有結果」和「沒有符合條件」之間閃動。
 */
internal fun isBopomofoComposition(composing: String): Boolean = composing.any { ch ->
    ch in '㄀'..'ㄯ' || ch in 'ㆠ'..'ㆿ' ||
        ch == 'ˊ' || ch == 'ˇ' || ch == 'ˋ' || ch == '˙'
}
