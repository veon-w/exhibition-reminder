package com.exporeminder.ui.screens

import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.exporeminder.BuildConfig
import com.exporeminder.ui.AppViewModel
import com.exporeminder.ui.Kind
import com.exporeminder.ui.UiState

private val SOURCE_NAMES = mapOf(
    "moc" to "文化部", "twtc" to "世貿/南港", "udn" to "udn 售票",
    "ff" to "開拓動漫", "cwt" to "CWT",
)

/** "moc=ok, twtc=stale" → "文化部 正常・世貿/南港 這次沒抓到(沿用前一次)" */
internal fun humanizeSourceStatus(raw: String): String =
    raw.split(",").mapNotNull { part ->
        val (k, v) = part.trim().split("=").takeIf { it.size == 2 } ?: return@mapNotNull null
        val name = SOURCE_NAMES[k.trim()] ?: k.trim()
        val status = if (v.trim() == "ok") "正常" else "這次沒抓到(沿用前一次)"
        "$name $status"
    }.joinToString("・")

@Composable
fun SettingsScreen(
    modifier: Modifier = Modifier,
    state: UiState,
    onSaveUrl: (String) -> Unit,
    onSyncNow: () -> Unit,
    onTheme: (String) -> Unit,
    onKindPrefs: (List<Pair<Kind, Boolean>>) -> Unit,
    onClosingDays: (first: Int, second: Int) -> Unit,
    onSaleDays: (Int) -> Unit,
    onPreOpenDays: (Int) -> Unit,
    batteryExempt: Boolean,
    onRequestBatteryExempt: () -> Unit,
    exactAlarmAllowed: Boolean,
    onRequestExactAlarm: () -> Unit,
    notificationsEnabled: Boolean,
    onOpenNotificationSettings: () -> Unit,
    onOpenUrl: (String) -> Unit,
    onExport: (Uri, (Int) -> Unit) -> Unit,
    onImport: (Uri, (AppViewModel.ImportResult?) -> Unit) -> Unit,
) {
    val context = LocalContext.current
    val keyboard = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current
    // 存網址後會切回清單:先收起鍵盤,否則鍵盤會留在清單上蓋住半個畫面
    fun dismissKeyboard() {
        focusManager.clearFocus()
        keyboard?.hide()
    }
    fun toast(msg: String) = Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        uri?.let { onExport(it) { n -> toast(if (n >= 0) "已匯出 $n 筆追蹤" else "匯出失敗") } }
    }
    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        uri?.let {
            onImport(it) { r ->
                toast(
                    when {
                        r == null -> "匯入失敗(檔案格式不對?)"
                        r.total == 0 -> "檔案裡沒有追蹤項目"
                        // 對不上任何展覽的筆數要講清楚,否則使用者會以為匯入壞了
                        r.matchedUnavailable > 0 ->
                            "已匯入 ${r.added} 筆,其中 ${r.matchedUnavailable} 筆要等同步後才會出現"
                        else -> "已匯入 ${r.added} 筆追蹤"
                    }
                )
            }
        }
    }
    val cfg = state.settings

    // 草稿只在設定第一次讀到時初始化一次。以前 LaunchedEffect(cfg) 會在任何設定變動時
    // (切主題、調類別、背景同步寫入時間)把四個欄位全部蓋回已存的值,剛打的字就不見了。
    // rememberSaveable:旋轉後草稿還在。
    var initialized by rememberSaveable { mutableStateOf(false) }
    var url by rememberSaveable { mutableStateOf("") }
    var first by rememberSaveable { mutableStateOf("") }
    var second by rememberSaveable { mutableStateOf("") }
    var saleDays by rememberSaveable { mutableStateOf("") }
    var preOpen by rememberSaveable { mutableStateOf("") }
    LaunchedEffect(cfg != null) {
        if (!initialized && cfg != null) {
            url = cfg.jsonUrl
            first = cfg.closingFirstDays.toString()
            second = cfg.closingSecondDays.toString()
            saleDays = cfg.saleNoticeDays.toString()
            preOpen = cfg.preOpenDays.toString()
            initialized = true
        }
    }

    /** 閉展前兩段天數:合法才存(改了就存,不用按儲存);不合法時回傳說明。 */
    fun closingProblem(f: String, s: String): String? {
        val fi = f.toIntOrNull()
        val si = s.toIntOrNull()
        return when {
            fi == null || si == null -> "請填入天數"
            fi !in 1..365 || si !in 1..365 -> "天數要在 1–365 之間"
            fi <= si -> "第一次的天數要比第二次多(例如 14 / 3)"
            else -> null
        }
    }
    fun onClosingEdited(f: String, s: String) {
        first = f
        second = s
        if (closingProblem(f, s) == null) onClosingDays(f.toInt(), s.toInt())
    }
    val numberKeyboard = KeyboardOptions(keyboardType = KeyboardType.Number)
    val syncing = state.syncing

    Column(
        modifier
            .fillMaxWidth()
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // ---- 版本 ----
        Text(
            "版本 ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (cfg?.updateAvailable == true) {
            Surface(
                color = MaterialTheme.colorScheme.primaryContainer,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        "有新版本 v${cfg.latestVersionName} 可以下載",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                    if (cfg.latestVersionNotes.isNotBlank()) {
                        Text(cfg.latestVersionNotes, style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer)
                    }
                    if (cfg.latestVersionUrl.isNotEmpty()) {
                        Button(onClick = { onOpenUrl(cfg.latestVersionUrl) }) { Text("下載新版") }
                    } else {
                        Text("請向分享 app 給你的人索取新版", style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer)
                    }
                }
            }
        }

        // ---- 資料來源 ----
        Text("資料來源", style = MaterialTheme.typography.titleMedium)
        OutlinedTextField(
            value = url,
            onValueChange = { url = it },
            label = { Text("exhibitions.json 網址") },
            placeholder = { Text("https://raw.githubusercontent.com/你的帳號/repo/main/data/exhibitions.json") },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { dismissKeyboard() }),
            singleLine = true,   // 網址不能有換行;以前多行欄位按 Enter 會把換行存進網址
            modifier = Modifier.fillMaxWidth(),
        )
        val urlDirty = initialized && url.trim() != cfg?.jsonUrl.orEmpty()
        if (urlDirty) {
            Text("網址已修改,按「儲存並同步」才會生效", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error)
        } else {
            Text("部署方式見專案 README(把 scraper 放上你的 GitHub 即可)",
                style = MaterialTheme.typography.bodySmall)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { dismissKeyboard(); onSaveUrl(url.trim()) }, enabled = url.isNotBlank() && urlDirty) {
                Text("儲存並同步")
            }
            OutlinedButton(
                onClick = onSyncNow,
                enabled = cfg?.jsonUrl?.isNotEmpty() == true && !syncing,
            ) { Text(if (syncing) "同步中…" else "立即同步") }
        }
        cfg?.let {
            Column {
                if (it.lastSyncAt.isNotEmpty()) Text("上次同步:${it.lastSyncAt.replace('T', ' ')}",
                    style = MaterialTheme.typography.bodySmall)
                if (it.lastGeneratedAt.isNotEmpty()) Text("資料產生於:${it.lastGeneratedAt.take(16).replace('T', ' ')}",
                    style = MaterialTheme.typography.bodySmall)
                if (it.sourceStatus.isNotEmpty()) Text("各來源:${humanizeSourceStatus(it.sourceStatus)}",
                    style = MaterialTheme.typography.bodySmall)
                if (it.lastSyncError.isNotEmpty()) Text("上次同步失敗:${it.lastSyncError}",
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall)
            }
        }

        // ---- 主題 ----
        Text("主題", style = MaterialTheme.typography.titleMedium)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("system" to "跟隨系統", "light" to "亮色", "dark" to "暗色").forEach { (key, label) ->
                FilterChip(
                    selected = (cfg?.theme ?: "system") == key,
                    onClick = { onTheme(key) },
                    label = { Text(label) },
                )
            }
        }

        // ---- 提醒 ----
        Text("提醒", style = MaterialTheme.typography.titleMedium)
        Text(
            "所有提醒(開展前、開展日、閉展前、開賣、每週摘要)只會針對你按 ☆ 追蹤的展覽發送;" +
                "沒追蹤的展覽不會發任何通知。追蹤中的展覽可在詳情頁單獨靜音。" +
                "晚上 10 點到早上 8 點不發日期提醒,會留到早上。",
            style = MaterialTheme.typography.bodySmall,
        )
        if (!notificationsEnabled) {
            Text(
                "⚠ 這支手機關掉了本 app 的通知,所有提醒都收不到",
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
            )
            OutlinedButton(onClick = onOpenNotificationSettings) { Text("開啟通知") }
        }
        if (batteryExempt) {
            Text("✅ 已加入省電白名單,每日提醒可正常運作",
                style = MaterialTheme.typography.bodySmall)
        } else {
            OutlinedButton(onClick = onRequestBatteryExempt) {
                Text("⚠ 允許背景運作(否則省電機制可能擋掉提醒)")
            }
        }
        // Android 12/12L 的精確鬧鐘預設關閉。沒開的話提醒仍會發,但時間會漂。
        if (!exactAlarmAllowed) {
            Text(
                "⚠ 系統未允許「鬧鐘與提醒」,每日同步時間可能不準(會晚幾分鐘到幾小時)",
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
            )
            OutlinedButton(onClick = onRequestExactAlarm) {
                Text("開啟鬧鐘與提醒權限")
            }
        }
        Text("改了就會自動儲存。", style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)

        Text("開展前提醒", style = MaterialTheme.typography.titleSmall)
        val preOpenValue = preOpen.toIntOrNull()
        OutlinedTextField(
            value = preOpen,
            onValueChange = { v ->
                preOpen = v.filter(Char::isDigit).take(2)
                preOpen.toIntOrNull()?.takeIf { it in 0..30 }?.let(onPreOpenDays)
            },
            label = { Text("開展前幾天提醒") },
            supportingText = {
                Text(
                    when {
                        preOpenValue == null || preOpenValue !in 0..30 -> "請填 0–30(0 = 不提醒)"
                        preOpenValue == 0 -> "不提醒"
                        preOpenValue == 1 -> "開展前一天提醒「明天開始」"
                        else -> "開展前 $preOpenValue 天提醒"
                    }
                )
            },
            isError = preOpenValue == null || preOpenValue !in 0..30,
            keyboardOptions = numberKeyboard,
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )

        Text("閉展前提醒", style = MaterialTheme.typography.titleSmall)
        val closingError = if (initialized) closingProblem(first, second) else null
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = first, onValueChange = { onClosingEdited(it.filter(Char::isDigit).take(3), second) },
                label = { Text("第一次(天)") }, modifier = Modifier.weight(1f),
                isError = closingError != null, keyboardOptions = numberKeyboard, singleLine = true,
            )
            OutlinedTextField(
                value = second, onValueChange = { onClosingEdited(first, it.filter(Char::isDigit).take(3)) },
                label = { Text("第二次(天)") }, modifier = Modifier.weight(1f),
                isError = closingError != null, keyboardOptions = numberKeyboard, singleLine = true,
            )
        }
        Text(
            closingError?.let { "⚠ $it(尚未儲存)" }
                ?: "閉展前 $first 天、$second 天各提醒一次,最後一天再提醒一次。長期展不發閉展提醒。",
            style = MaterialTheme.typography.bodySmall,
            color = if (closingError != null) MaterialTheme.colorScheme.error
            else MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Text("開賣前提醒", style = MaterialTheme.typography.titleSmall)
        val saleValue = saleDays.toIntOrNull()
        OutlinedTextField(
            value = saleDays,
            onValueChange = { v ->
                saleDays = v.filter(Char::isDigit).take(3)
                saleDays.toIntOrNull()?.takeIf { it in 0..365 }?.let(onSaleDays)
            },
            label = { Text("開賣前幾天提醒") },
            supportingText = { Text("目前只有 udn 售票的檔期有開賣時間資料") },
            isError = saleValue == null || saleValue !in 0..365,
            keyboardOptions = numberKeyboard,
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )

        // ---- 類別 ----
        Text("類別顯示與順序", style = MaterialTheme.typography.titleMedium)
        Text("關掉的類別不會出現在清單(已追蹤的不受影響)",
            style = MaterialTheme.typography.bodySmall)
        val prefs = Kind.parsePrefs(cfg?.kindPrefs ?: "")
        prefs.forEachIndexed { i, (kind, enabled) ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(
                    onClick = {
                        val m = prefs.toMutableList()
                        m[i] = m[i - 1].also { m[i - 1] = m[i] }
                        onKindPrefs(m)
                    },
                    enabled = i > 0,
                ) { Icon(Icons.Filled.KeyboardArrowUp, contentDescription = "${kind.label}上移") }
                IconButton(
                    onClick = {
                        val m = prefs.toMutableList()
                        m[i] = m[i + 1].also { m[i + 1] = m[i] }
                        onKindPrefs(m)
                    },
                    enabled = i < prefs.lastIndex,
                ) { Icon(Icons.Filled.KeyboardArrowDown, contentDescription = "${kind.label}下移") }
                Text(kind.label, Modifier.weight(1f))
                Switch(
                    checked = enabled,
                    onCheckedChange = { on ->
                        onKindPrefs(prefs.mapIndexed { j, p -> if (j == i) p.first to on else p })
                    },
                    modifier = Modifier.semantics { contentDescription = "顯示${kind.label}" },
                )
            }
        }

        // ---- 備份 ----
        Text("追蹤清單備份(換手機用)", style = MaterialTheme.typography.titleMedium)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { exportLauncher.launch("expo-follows.json") }) {
                Text("匯出")
            }
            OutlinedButton(onClick = { importLauncher.launch(arrayOf("application/json")) }) {
                Text("匯入")
            }
        }
    }
}
