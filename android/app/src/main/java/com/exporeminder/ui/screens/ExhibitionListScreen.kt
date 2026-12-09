package com.exporeminder.ui.screens

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import android.os.CancellationSignal
import android.provider.CalendarContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import coil.compose.AsyncImage
import com.exporeminder.R
import com.exporeminder.data.SyncRepository
import com.exporeminder.data.db.ExhibitionEntity
import com.exporeminder.ui.CITY_UNKNOWN
import com.exporeminder.ui.ExhibitionRow
import com.exporeminder.ui.Kind
import com.exporeminder.ui.Tab as UiTab
import com.exporeminder.ui.UiState
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val SOURCE_LABEL = mapOf(
    "moc" to "藝文", "udn" to "特展", "twtc" to "商展",
    "ff" to "同人展", "cwt" to "同人展",
)

private val ONGOING_GREEN = Color(0xFF4CAF50)
private val UPCOMING_ORANGE = Color(0xFFFF9800)

// 已追蹤的星星:亮色底上用深一點的琥珀色(對比約 3.3:1,舊的 #FFC107 只有約 1.3:1),深色底上用亮琥珀
private val STAR_ON_LIGHT = Color(0xFFC77C00)
private val STAR_ON_DARK = Color(0xFFFFC107)

/** 閉展日只是登錄佔位值時的中性說明(取代閉展倒數)。 */
const val PROVISIONAL_HINT = "長期展・年底可能續展"

private fun cardLabel(ex: ExhibitionEntity): String =
    if (ex.category == "演唱會") "演唱會" else SOURCE_LABEL[ex.source] ?: ex.source

private val MONTH_DAY = DateTimeFormatter.ofPattern("M/d")

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ExhibitionListScreen(
    modifier: Modifier = Modifier,
    state: UiState,
    searchField: TextFieldValue,
    onSearchChange: (TextFieldValue) -> Unit,
    onTab: (UiTab) -> Unit,
    onKind: (Kind) -> Unit,
    onToggleCity: (String) -> Unit,
    onClearCities: () -> Unit,
    onToggleFollow: (ExhibitionRow) -> Unit,
    onToggleMute: (ExhibitionRow) -> Unit,
    onFreeOnly: (Boolean) -> Unit,
    onAcgOnly: (Boolean) -> Unit,
    onDistanceMode: (Boolean) -> Unit,
    onLocation: (Double, Double) -> Unit,
    onLocationFailed: (String) -> Unit,
    onDismissLocationNotice: () -> Unit,
    onClearFilters: () -> Unit,
    onOpenDetail: (String) -> Unit,
    onCloseDetail: () -> Unit,
    onSyncNow: () -> Unit,
    onOpenUrl: (String) -> Unit,
    onDismissUpdate: (Int) -> Unit,
    batteryExempt: Boolean,
    onRequestBatteryExempt: () -> Unit,
) {
    var cityPanelOpen by rememberSaveable { mutableStateOf(false) }
    val context = LocalContext.current
    // 進行中的定位請求,重按或離開畫面時要能取消
    var locateSignal by remember { mutableStateOf<CancellationSignal?>(null) }
    val listState = rememberLazyListState()

    // 換篩選、分頁或搜尋時捲回最上面。以前清單會停在中段,最緊急的「今天最後一天」被藏在上面。
    // 用 rememberSaveable 記住上一次的條件:旋轉後條件沒變就不要把使用者捲回頂端。
    val filterKey = listOf(
        state.tab.name, state.query, state.kind.name, state.selectedCities.sorted().joinToString(","),
        state.freeOnly.toString(), state.acgOnly.toString(), state.distanceMode.toString(),
    ).joinToString("|")
    var lastFilterKey by rememberSaveable { mutableStateOf(filterKey) }
    LaunchedEffect(filterKey) {
        if (filterKey != lastFilterKey) {
            lastFilterKey = filterKey
            listState.scrollToItem(0)
        }
    }

    /**
     * 主動取一次目前位置。
     *
     * 以前只用 getLastKnownLocation():手機沒快取過位置時它回 null,整個功能就靜默失效
     * ——使用者按了晶片什麼都不會發生、也沒有任何說明。現在改用 getCurrentLocation
     * (API 30+)主動要一個新的定位;API 26–29 沒有這個方法,退回上次已知位置,
     * 但真的拿不到時一定要講,不再靜默。
     */
    fun grabLocation() {
        val lm = context.getSystemService(LocationManager::class.java)
        if (lm == null) {
            onLocationFailed("這台裝置沒有定位服務,無法排序")
            return
        }
        if (!lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER) &&
            !lm.isProviderEnabled(LocationManager.GPS_PROVIDER)
        ) {
            onLocationFailed("系統定位已關閉,請開啟後再試(設定 → 位置)")
            return
        }
        fun fallbackLastKnown() {
            val last = lm.allProviders.firstNotNullOfOrNull {
                runCatching { lm.getLastKnownLocation(it) }.getOrNull()
            }
            if (last != null) {
                onLocation(last.latitude, last.longitude)
                onDistanceMode(true)
                // 快取位置可能很久以前;明講是快取,免得使用者以為是剛剛的定位而不解為何排序怪
                last.time?.let { onLocationFailed("目前定位收不到訊號,暫用上次已知位置排序") }
            } else {
                onLocationFailed("暫時拿不到位置,請確認已允許定位後再試一次")
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            locateSignal?.cancel()
            val signal = CancellationSignal()
            locateSignal = signal
            runCatching {
                lm.getCurrentLocation(
                    LocationManager.NETWORK_PROVIDER, signal,
                    context.mainExecutor,
                ) { loc ->
                    locateSignal = null
                    if (loc != null) {
                        onLocation(loc.latitude, loc.longitude)
                        onDistanceMode(true)
                    } else {
                        fallbackLastKnown()   // 主動取失敗,至少用上次已知位置
                    }
                }
            }.onFailure {
                locateSignal = null
                fallbackLastKnown()
            }
        } else {
            fallbackLastKnown()
        }
    }

    val locPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) grabLocation()
        else onLocationFailed("沒有定位權限,無法依距離排序(可到系統設定開啟)")
    }

    Column(modifier.fillMaxSize()) {
        // 只有分頁固定在上面;橫幅、搜尋框、篩選晶片都放進清單裡跟著捲走。
        // 以前它們全部固定在清單外,直向吃掉 37–40% 的畫面,橫向時清單只剩一條縫。
        TabRow(selectedTabIndex = if (state.tab == UiTab.ALL) 0 else 1) {
            Tab(state.tab == UiTab.ALL, onClick = { onTab(UiTab.ALL) },
                text = { Text("全部") })
            Tab(state.tab == UiTab.FOLLOWED, onClick = { onTab(UiTab.FOLLOWED) },
                text = { Text("追蹤中") })
        }
        LazyColumn(
            Modifier.fillMaxSize(),
            state = listState,
            contentPadding = PaddingValues(bottom = 16.dp),
        ) {
            // 橫幅和搜尋框放在同一個一定存在的項目裡。LazyColumn 會用「第一個可見項目的 key」
            // 固定捲動位置:如果橫幅是各自獨立的項目,晚一步出現(設定載入後才知道有新版、
            // 同步失敗)時會被插在可見區域上方,使用者根本看不到。放在同一個項目裡,
            // 橫幅出現時只是這個項目變高,下面的內容往下推。
            item(key = "hdr-top") {
                Column {
                    if (state.showUpdateBanner) {
                        UpdateBanner(state, onOpenUrl = onOpenUrl, onDismiss = onDismissUpdate)
                    }
                    syncProblemText(state)?.let { (text, action) ->
                        Text(
                            text,
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier
                                .fillMaxWidth()
                                .then(
                                    when (action) {
                                        SyncProblemAction.RETRY -> Modifier.clickable(onClick = onSyncNow)
                                        SyncProblemAction.UPDATE -> Modifier.clickable {
                                            state.settings?.latestVersionUrl?.takeIf { it.isNotEmpty() }?.let(onOpenUrl)
                                        }
                                        SyncProblemAction.NONE -> Modifier
                                    }
                                )
                                .padding(horizontal = 16.dp, vertical = 6.dp),
                        )
                    }
                    if (!batteryExempt) {
                        Text(
                            "⚠ 省電機制可能擋住每日提醒,點此允許背景運作",
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(onClick = onRequestBatteryExempt)
                                .padding(horizontal = 16.dp, vertical = 4.dp),
                        )
                    }
                    // 「離我近」失敗或目前用了上次快取位置時的說明;點一下可關掉
                    state.locationNotice?.let { notice ->
                        Text(
                            text = notice,
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(onClick = onDismissLocationNotice)
                                .padding(horizontal = 16.dp, vertical = 4.dp),
                        )
                    }
                    OutlinedTextField(
                        value = searchField,
                        onValueChange = onSearchChange,
                        placeholder = { Text("搜尋展名 / 場地 / 縣市 / 主辦") },
                        leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
                        trailingIcon = {
                            if (searchField.text.isNotEmpty()) {
                                IconButton(onClick = { onSearchChange(TextFieldValue("")) }) {
                                    Icon(Icons.Filled.Close, contentDescription = "清除搜尋")
                                }
                            }
                        },
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                }
            }
            // 「類別」是單選,和下面的地區/免費/離我近(各自獨立開關)分開兩列,
            // 免得三種不同行為的晶片混在一起讓人分不出是單選還是多選。
            item(key = "hdr-kinds") {
                Row(
                    Modifier
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "類別",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    (listOf(Kind.ALL) + state.kindPrefs.filter { it.second }.map { it.first }).forEach { k ->
                        FilterChip(
                            selected = state.kind == k,
                            onClick = { onKind(k) },
                            label = { Text(k.label) },
                        )
                        // 「漫展/ACG」是跨來源的內容篩選,可以跟上面的類別疊加,不是類別之一。
                        // 所以做成勾選樣式(前面帶勾號、選取時不填色),跟單選的類別晶片明顯不同;
                        // 如果做成一樣的填色晶片,使用者會以為切到別的類別就該把它取消掉。
                        if (k == Kind.ALL) {
                            FilterChip(
                                selected = state.acgOnly,
                                onClick = { onAcgOnly(!state.acgOnly) },
                                label = { Text("漫展/ACG") },
                                leadingIcon = {
                                    if (state.acgOnly) {
                                        Icon(
                                            Icons.Filled.Check,
                                            contentDescription = null,
                                            modifier = Modifier.size(16.dp),
                                        )
                                    }
                                },
                            )
                        }
                    }
                }
            }
            item(key = "hdr-filters") {
                Row(
                    Modifier
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "篩選",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    FilterChip(
                        selected = state.selectedCities.isNotEmpty(),
                        onClick = { cityPanelOpen = !cityPanelOpen },
                        label = {
                            val n = state.selectedCities.size
                            Text(if (n == 0) "地區 ▾" else "地區($n) " + if (cityPanelOpen) "▴" else "▾")
                        },
                    )
                    FilterChip(
                        selected = state.freeOnly,
                        onClick = { onFreeOnly(!state.freeOnly) },
                        label = { Text("免費") },
                    )
                    FilterChip(
                        selected = state.distanceMode,
                        onClick = {
                            if (state.distanceMode) {
                                onDistanceMode(false)
                            } else if (ContextCompat.checkSelfPermission(
                                    context, Manifest.permission.ACCESS_COARSE_LOCATION
                                ) == PackageManager.PERMISSION_GRANTED
                            ) {
                                grabLocation()
                            } else {
                                locPermission.launch(Manifest.permission.ACCESS_COARSE_LOCATION)
                            }
                        },
                        label = { Text("離我近") },
                    )
                }
            }
            item(key = "hdr-cities") {
                AnimatedVisibility(visible = cityPanelOpen) {
                    FlowRow(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        state.cityOptions.forEach { (city, count) ->
                            FilterChip(
                                selected = city in state.selectedCities,
                                onClick = { onToggleCity(city) },
                                label = {
                                    Text(if (city == CITY_UNKNOWN) "未標地區($count)" else "$city($count)")
                                },
                            )
                        }
                        if (state.selectedCities.isNotEmpty()) {
                            AssistChip(onClick = onClearCities, label = { Text("清除") })
                        }
                    }
                }
            }
            // 篩選在兩個分頁共用:明講目前套了哪些條件(以前切到「追蹤中」會默默只剩符合篩選的)
            if (state.filtersActive && state.rows.isNotEmpty()) {
                item(key = "hdr-filter-hint") {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            "已套用:" + state.filterSummary.joinToString("、") + "(${state.rows.size} 檔)",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        TextButton(onClick = onClearFilters) { Text("清除篩選") }
                    }
                }
            }
            when {
                // 資料庫還沒讀完:不要先閃一下「沒有資料」
                !state.loaded -> item(key = "body-loading") {
                    Box(Modifier.fillMaxWidth().padding(48.dp), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator()
                    }
                }
                state.rows.isEmpty() -> item(key = "body-empty") {
                    EmptyState(state, onClearFilters = onClearFilters, onSyncNow = onSyncNow)
                }
                else -> items(state.rows, key = { it.ex.id }) { row ->
                    ExhibitionCard(
                        row, onToggleFollow,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    ) { onOpenDetail(row.ex.id) }
                }
            }
        }
    }

    // 詳情一律從 VM 依 id 即時算出(以前存的是點開當下的快照,按「靜音」按鈕不會變)
    state.detailRow?.let { row ->
        DetailDialog(
            row,
            udnLinks = state.detailUdnLinks,
            onDismiss = onCloseDetail,
            onToggleFollow = onToggleFollow,
            onToggleMute = onToggleMute,
            onOpenUrl = onOpenUrl,
        )
    }
}

private enum class SyncProblemAction { NONE, RETRY, UPDATE }

/**
 * 清單頂端的同步問題說明。分兩種原因,文案不同:
 * 這支手機同步失敗(沒網路、網址錯、格式比 app 新)/ 伺服器上的資料本身太舊。
 */
private fun syncProblemText(state: UiState): Pair<String, SyncProblemAction>? {
    val cfg = state.settings ?: return null
    if (cfg.jsonUrl.isEmpty()) return null
    val err = state.syncError
    if (err == SyncRepository.ERR_SCHEMA) {
        return if (cfg.updateAvailable && cfg.latestVersionUrl.isNotEmpty())
            "⚠ 資料格式已更新,這個版本看不懂新資料。點此下載新版 v${cfg.latestVersionName}" to SyncProblemAction.UPDATE
        else "⚠ 資料格式已更新,這個版本看不懂新資料,請向分享 app 給你的人索取新版" to SyncProblemAction.NONE
    }
    // 還沒有任何資料時,空清單本身會說明;這裡只處理「有舊資料可看,但同步失敗」
    if (err.isNotEmpty() && state.rows.isNotEmpty()) {
        return "⚠ 這支手機上次同步失敗:$err。點此重試" to SyncProblemAction.RETRY
    }
    state.serverStaleDays?.let { days ->
        return "⚠ 伺服器上的展覽資料已經 $days 天沒有更新,清單可能不是最新的" to SyncProblemAction.NONE
    }
    return null
}

@Composable
private fun UpdateBanner(state: UiState, onOpenUrl: (String) -> Unit, onDismiss: (Int) -> Unit) {
    val cfg = state.settings ?: return
    Surface(
        color = MaterialTheme.colorScheme.primaryContainer,
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp),
    ) {
        Row(Modifier.padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                if (cfg.latestVersionUrl.isNotEmpty()) "有新版本 v${cfg.latestVersionName} 可以下載"
                else "有新版本 v${cfg.latestVersionName},請向分享 app 給你的人索取",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
                modifier = Modifier.weight(1f).padding(vertical = 8.dp),
            )
            if (cfg.latestVersionUrl.isNotEmpty()) {
                TextButton(onClick = { onOpenUrl(cfg.latestVersionUrl) }) { Text("下載") }
            }
            IconButton(onClick = { onDismiss(cfg.latestVersionCode) }) {
                Icon(Icons.Filled.Close, contentDescription = "關閉新版提示")
            }
        }
    }
}

@Composable
private fun EmptyState(state: UiState, onClearFilters: () -> Unit, onSyncNow: () -> Unit) {
    val tabName = if (state.tab == UiTab.ALL) "全部" else "追蹤中"
    val (title, body) = when {
        state.filtersActive -> "沒有符合條件的展覽" to
            "「$tabName」分頁裡沒有符合以下條件的展覽:\n${state.filterSummary.joinToString("、")}"
        state.tab == UiTab.FOLLOWED -> "還沒有追蹤的展覽" to
            "到「全部」分頁按卡片右邊的 ☆ 就會出現在這裡。"
        state.syncing -> (if (state.neverSynced) "第一次同步中…" else "同步中…") to
            "正在下載展覽資料,通常幾秒鐘就好。"
        // 錯誤原因本身已經說了該怎麼辦(沒網路 / 網址錯 / 伺服器問題),不再加一句可能不對的建議
        state.syncError.isNotEmpty() -> "同步失敗" to "${state.syncError}。"
        else -> "目前沒有展覽資料" to "按下面的按鈕同步一次試試。"
    }
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .fillMaxWidth()
            .padding(32.dp),
    ) {
        if (state.syncing && !state.filtersActive && state.tab == UiTab.ALL) {
            CircularProgressIndicator()
            Spacer(Modifier.height(16.dp))
        }
        Text(title, style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(8.dp))
        Text(
            body,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        when {
            state.filtersActive -> {
                Spacer(Modifier.height(16.dp))
                Button(onClick = onClearFilters) { Text("清除所有篩選") }
            }
            state.tab == UiTab.ALL && !state.syncing -> {
                Spacer(Modifier.height(16.dp))
                Button(onClick = onSyncNow) { Text("立即同步") }
            }
        }
    }
}

/** 卡片上的徽章:文字、是否為緊急(紅字)。閉展日只是佔位值的長期展不顯示倒數。 */
private fun badgeFor(row: ExhibitionRow): Pair<String, Boolean>? {
    val ex = row.ex
    return when {
        row.notStarted && row.daysToStart == 1L -> "明天開展" to false
        row.notStarted && row.daysToStart != null && row.daysToStart <= 14 ->
            "${row.daysToStart} 天後開展" to false
        row.notStarted -> runCatching { LocalDate.parse(ex.startDate).format(MONTH_DAY) }
            .getOrNull()?.let { "$it 開展" to false } ?: ("即將開展" to false)
        row.provisional -> PROVISIONAL_HINT to false
        row.daysLeft == 0L ->
            ("今天最後一天" + (ex.closeTime?.takeIf { it.isNotEmpty() }?.let { "(開放至 $it)" } ?: "")) to true
        row.daysLeft != null && row.daysLeft <= 14 -> "剩 ${row.daysLeft} 天" to true
        else -> null
    }
}

@Composable
private fun FollowStar(followed: Boolean, onClick: () -> Unit) {
    val darkSurface = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    IconButton(onClick = onClick) {
        if (followed) {
            Icon(
                Icons.Filled.Star,
                contentDescription = "取消追蹤",
                tint = if (darkSurface) STAR_ON_DARK else STAR_ON_LIGHT,
            )
        } else {
            Icon(
                painterResource(R.drawable.ic_star_border),
                contentDescription = "追蹤",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun ExhibitionCard(
    row: ExhibitionRow,
    onToggleFollow: (ExhibitionRow) -> Unit,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val ex = row.ex
    val border = when {
        row.notStarted -> row.daysToStart?.takeIf { it <= 14 }
            ?.let { BorderStroke(2.dp, UPCOMING_ORANGE) }
        else -> BorderStroke(2.dp, ONGOING_GREEN)
    }
    Card(modifier.fillMaxWidth().clickable(onClick = onClick), border = border) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            if (ex.imageUrl.isNotEmpty()) {
                AsyncImage(
                    model = ex.imageUrl,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .size(64.dp)
                        .clip(RoundedCornerShape(8.dp)),
                )
                Spacer(Modifier.width(10.dp))
            }
            Column(Modifier.weight(1f)) {
                Text(
                    ex.title, style = MaterialTheme.typography.titleMedium,
                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
                val hours = if (!ex.openTime.isNullOrEmpty() && !ex.closeTime.isNullOrEmpty())
                    " · ${ex.openTime}–${ex.closeTime}" else ""
                Text(
                    "${ex.startDate} ~ ${ex.endDate}$hours",
                    style = MaterialTheme.typography.bodySmall,
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(vertical = 2.dp),
                ) {
                    // 類別只是標籤:以前用可點的 AssistChip,點了沒反應還吃掉點卡片的動作
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = MaterialTheme.colorScheme.secondaryContainer,
                    ) {
                        Text(
                            cardLabel(ex),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }
                    badgeFor(row)?.let { (text, urgent) ->
                        Text(
                            text,
                            color = when {
                                urgent -> MaterialTheme.colorScheme.error
                                row.notStarted -> MaterialTheme.colorScheme.tertiary
                                else -> MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    row.distanceKm?.let {
                        Text("%.1f km".format(it), style = MaterialTheme.typography.labelMedium)
                    }
                }
                // 地點獨立一行(以前和類別、倒數擠在同一行,地點常常整個被吃掉)
                val place = listOf(ex.city, ex.venueName).filter { it.isNotEmpty() }
                    .distinct().joinToString(" ")
                if (place.isNotEmpty()) {
                    Text(
                        place, style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                }
                row.saleDisplay?.let {
                    Text("🎫 $it", style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary)
                }
                if (row.udnHint != null && ex.source != "udn") {
                    Text(row.udnHint, style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary)
                }
                if (row.muted) {
                    Text("🔕 已靜音", style = MaterialTheme.typography.labelSmall)
                }
                if (ex.removedAt != null) {
                    Text("⚠ 來源已移除,資訊可能過期", style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error)
                }
            }
            Spacer(Modifier.width(8.dp))
            FollowStar(row.followed) { onToggleFollow(row) }
        }
    }
}

private fun addToCalendar(context: Context, row: ExhibitionRow) {
    val ex = row.ex
    val zone = ZoneId.of("Asia/Taipei")
    fun epoch(d: String) = runCatching {
        LocalDate.parse(d).atStartOfDay(zone).toInstant().toEpochMilli()
    }.getOrNull()
    val begin = epoch(ex.startDate) ?: return
    val end = epoch(ex.endDate)?.plus(24 * 60 * 60 * 1000) ?: return  // 全天事件含最後一天
    val intent = Intent(Intent.ACTION_INSERT).apply {
        data = CalendarContract.Events.CONTENT_URI
        putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, begin)
        putExtra(CalendarContract.EXTRA_EVENT_END_TIME, end)
        putExtra(CalendarContract.EXTRA_EVENT_ALL_DAY, true)
        putExtra(CalendarContract.Events.TITLE, ex.title)
        putExtra(CalendarContract.Events.EVENT_LOCATION,
            listOf(ex.venueName, ex.address).filter { it.isNotEmpty() }.joinToString(" "))
        putExtra(CalendarContract.Events.DESCRIPTION,
            listOf(ex.ticketUrl, ex.officialUrl).filter { it.isNotEmpty() }.joinToString("\n"))
    }
    runCatching { context.startActivity(intent) }
}

/**
 * 詳情對話框。內容可以捲動,標題也放在捲動區裡 —— 長標題加大字級時,
 * 以前會把按鈕擠出畫面而且滑不動。追蹤/靜音/關閉固定在底部,一定按得到。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DetailDialog(
    row: ExhibitionRow,
    udnLinks: List<ExhibitionEntity>,
    onDismiss: () -> Unit,
    onToggleFollow: (ExhibitionRow) -> Unit,
    onToggleMute: (ExhibitionRow) -> Unit,
    onOpenUrl: (String) -> Unit,
) {
    val ex = row.ex
    val context = LocalContext.current
    AlertDialog(
        onDismissRequest = onDismiss,
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(ex.title, style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onSurface)
                if (ex.imageUrl.isNotEmpty()) {
                    AsyncImage(
                        model = ex.imageUrl,
                        contentDescription = null,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 180.dp)
                            .clip(RoundedCornerShape(8.dp)),
                    )
                }
                Text("展期:${ex.startDate} ~ ${ex.endDate}")
                if (row.provisional) {
                    // 12/31 = 文化部年度登錄的截止日;其他日期是標題帶「常設」的展,閉展日只是登錄上的期限
                    val annual = ex.endDate.endsWith("-12-31")
                    Text(
                        if (annual) "這檔是長期展。${ex.endDate} 是文化部年度登錄的期限,不一定是實際閉展日" +
                            "(多半會在明年續登),所以不會發閉展提醒。"
                        else "這檔是常設展。${ex.endDate} 只是登錄上的期限,不一定是實際閉展日," +
                            "所以不會發閉展提醒。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (!ex.openTime.isNullOrEmpty() && !ex.closeTime.isNullOrEmpty())
                    Text("開放時間:${ex.openTime}–${ex.closeTime}")
                if (ex.venueName.isNotEmpty() || ex.address.isNotEmpty())
                    Text("地點:${listOf(ex.venueName, ex.address).filter { it.isNotEmpty() }.joinToString("\n")}")
                if (ex.organizer.isNotEmpty()) Text("主辦:${ex.organizer}")
                if (ex.priceText.isNotEmpty()) Text("票價:${ex.priceText}")
                (row.saleDisplay ?: ex.saleStartText?.takeIf { it.isNotEmpty() })?.let {
                    Text("售票時間:$it")
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (ex.ticketUrl.isNotEmpty())
                        OutlinedButton({ onOpenUrl(ex.ticketUrl) }) { Text("購票頁") }
                    if (ex.officialUrl.isNotEmpty())
                        OutlinedButton({ onOpenUrl(ex.officialUrl) }) { Text("官網") }
                    OutlinedButton({ addToCalendar(context, row) }) { Text("行事曆") }
                }
                // 爬蟲配對到的 udn 同檔售票(開賣通知點進來時,購票頁就在這裡)
                udnLinks.forEach { udn ->
                    Column {
                        Text(
                            "🎫 udn 售票:${udn.title}(${udn.startDate} ~ ${udn.endDate})",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        if (udn.ticketUrl.isNotEmpty()) {
                            TextButton({ onOpenUrl(udn.ticketUrl) }) { Text("前往 udn 購票頁") }
                        }
                    }
                }
                if (ex.descriptionShort.isNotEmpty())
                    Text(ex.descriptionShort, style = MaterialTheme.typography.bodySmall)
                if (row.muted) Text("🔕 已靜音:不會收到這檔展的任何提醒",
                    style = MaterialTheme.typography.bodySmall)
                if (ex.removedAt != null) Text("⚠ 來源已移除,資訊可能過期",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = {
            Row {
                if (row.followed) {
                    TextButton({ onToggleMute(row) }) {
                        Text(if (row.muted) "取消靜音" else "靜音提醒")
                    }
                }
                TextButton({ onToggleFollow(row) }) {
                    Text(if (row.followed) "取消追蹤" else "追蹤")
                }
            }
        },
        dismissButton = { TextButton(onDismiss) { Text("關閉") } },
    )
}
