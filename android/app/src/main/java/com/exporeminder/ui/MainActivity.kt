package com.exporeminder.ui

import android.Manifest
import android.app.AlarmManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.intl.LocaleList
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.lifecycle.lifecycleScope
import com.exporeminder.data.SettingsStore
import com.exporeminder.sync.AlarmScheduler
import com.exporeminder.ui.screens.ExhibitionListScreen
import com.exporeminder.ui.screens.SettingsScreen
import kotlinx.coroutines.launch

/**
 * 字形用繁中:系統語系不是中文時,沒指定語系的中文會用簡體字形顯示(例如「全」)。
 * 每個文字樣式都帶上 zh-TW。
 */
private val ZH_TW = LocaleList("zh-TW")
private val AppTypography: Typography = Typography().let { t ->
    t.copy(
        displayLarge = t.displayLarge.copy(localeList = ZH_TW),
        displayMedium = t.displayMedium.copy(localeList = ZH_TW),
        displaySmall = t.displaySmall.copy(localeList = ZH_TW),
        headlineLarge = t.headlineLarge.copy(localeList = ZH_TW),
        headlineMedium = t.headlineMedium.copy(localeList = ZH_TW),
        headlineSmall = t.headlineSmall.copy(localeList = ZH_TW),
        titleLarge = t.titleLarge.copy(localeList = ZH_TW),
        titleMedium = t.titleMedium.copy(localeList = ZH_TW),
        titleSmall = t.titleSmall.copy(localeList = ZH_TW),
        bodyLarge = t.bodyLarge.copy(localeList = ZH_TW),
        bodyMedium = t.bodyMedium.copy(localeList = ZH_TW),
        bodySmall = t.bodySmall.copy(localeList = ZH_TW),
        labelLarge = t.labelLarge.copy(localeList = ZH_TW),
        labelMedium = t.labelMedium.copy(localeList = ZH_TW),
        labelSmall = t.labelSmall.copy(localeList = ZH_TW),
    )
}

// 和 enableEdgeToEdge 預設的導覽列遮罩一樣:三鍵導覽列在淺色/深色底上都看得清楚
private val NAV_SCRIM_LIGHT = Color.argb(0xe6, 0xFF, 0xFF, 0xFF)
private val NAV_SCRIM_DARK = Color.argb(0x80, 0x1b, 0x1b, 0x1b)

class MainActivity : ComponentActivity() {

    companion object {
        const val EXTRA_EXHIBITION_ID = "exhibitionId"
    }

    private val vm: AppViewModel by viewModels()

    private val notifPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            notificationsEnabled.value = computeNotificationsEnabled()
        }

    // 通知點進來要開的展覽(onCreate / onNewIntent 都會塞),交給 VM 後清掉
    private val pendingDetailId = mutableStateOf<String?>(null)
    private val batteryExempt = mutableStateOf(true)
    private val exactAlarmAllowed = mutableStateOf(true)
    private val notificationsEnabled = mutableStateOf(true)

    /** 排得到精確鬧鐘嗎?API 31+ 要使用者授權(API 33+ 由 USE_EXACT_ALARM 自動授予)。 */
    private fun computeExactAlarmAllowed(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        val am = getSystemService(AlarmManager::class.java)
        return runCatching { am?.canScheduleExactAlarms() == true }.getOrDefault(false)
    }

    private fun computeNotificationsEnabled(): Boolean =
        NotificationManagerCompat.from(this).areNotificationsEnabled() &&
            (Build.VERSION.SDK_INT < 33 || ContextCompat.checkSelfPermission(
                this, Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED)

    @OptIn(ExperimentalMaterial3Api::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        // 只在第一次建立時讀通知帶來的展覽 id。旋轉、切換深色模式重建時 intent 還是同一個,
        // 以前每次都重讀,使用者已經關掉的詳情會一直再跳出來。
        if (savedInstanceState == null) consumeDetailExtra(intent)
        askNotificationPermissionOnce()

        setContent {
            val state by vm.state.collectAsState()
            val pendingId by pendingDetailId
            // rememberSaveable:旋轉、調整字級後仍停在設定頁(以前會被踢回清單,修改也一起不見)
            var showSettings by rememberSaveable { mutableStateOf(false) }
            val needSetup = state.settings != null && state.settings!!.jsonUrl.isEmpty()
            val onSettings = showSettings || needSetup

            LaunchedEffect(pendingId) {
                val id = pendingId ?: return@LaunchedEffect
                // 設定頁開著時清單(連同詳情對話框)根本沒被組進去,所以一定要先切回去,
                // 否則使用者點了通知只會看到設定頁,以為通知壞了。
                showSettings = false
                vm.openDetail(id)
                pendingDetailId.value = null
            }
            // 設定頁按返回鍵回清單(以前直接離開 app)。首次設定時沒有清單可回,交給系統。
            BackHandler(enabled = showSettings && !needSetup) { showSettings = false }

            val dark = when (state.settings?.theme) {
                "light" -> false
                "dark" -> true
                else -> isSystemInDarkTheme()
            }
            // 狀態列/導覽列圖示的深淺跟著 app 內的主題走(以前固定白色,亮色主題下看不見時間電量)
            DisposableEffect(dark) {
                enableEdgeToEdge(
                    statusBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT) { dark },
                    navigationBarStyle = SystemBarStyle.auto(NAV_SCRIM_LIGHT, NAV_SCRIM_DARK) { dark },
                )
                onDispose {}
            }
            MaterialTheme(
                colorScheme = if (dark) darkColorScheme() else lightColorScheme(),
                typography = AppTypography,
            ) {
                Scaffold(
                    topBar = {
                        TopAppBar(
                            title = { Text(if (onSettings) "設定" else "展覽提醒") },
                            navigationIcon = {
                                if (showSettings && !needSetup) {
                                    IconButton(onClick = { showSettings = false }) {
                                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                                    }
                                }
                            },
                            actions = {
                                if (!onSettings) IconButton(onClick = { showSettings = true }) {
                                    Icon(Icons.Filled.Settings, contentDescription = "設定")
                                }
                            }
                        )
                    }
                ) { padding ->
                    val content = Modifier.padding(padding).consumeWindowInsets(padding)
                    if (onSettings) {
                        SettingsScreen(
                            modifier = content,
                            state = state,
                            onSaveUrl = { url ->
                                vm.saveJsonUrlAndSync(url)
                                showSettings = false
                            },
                            onSyncNow = { vm.syncNow() },
                            onTheme = vm::setTheme,
                            onKindPrefs = vm::setKindPrefs,
                            onClosingDays = { f, s -> vm.saveClosingDays(f, s) },
                            onSaleDays = { vm.saveSaleNoticeDays(it) },
                            onPreOpenDays = { vm.savePreOpenDays(it) },
                            batteryExempt = batteryExempt.value,
                            onRequestBatteryExempt = ::requestBatteryExemption,
                            exactAlarmAllowed = exactAlarmAllowed.value,
                            onRequestExactAlarm = ::requestExactAlarmPermission,
                            notificationsEnabled = notificationsEnabled.value,
                            onOpenNotificationSettings = ::openNotificationSettings,
                            onOpenUrl = ::openUrl,
                            onExport = vm::exportFollows,
                            onImport = vm::importFollows,
                        )
                    } else {
                        ExhibitionListScreen(
                            modifier = content,
                            state = state,
                            searchField = vm.searchField,
                            onSearchChange = vm::onSearchChange,
                            onTab = vm::setTab,
                            onKind = vm::setKind,
                            onToggleCity = vm::toggleCity,
                            onClearCities = vm::clearCities,
                            onToggleFollow = vm::toggleFollow,
                            onToggleMute = vm::toggleMute,
                            onFreeOnly = vm::setFreeOnly,
                            onAcgOnly = vm::setAcgOnly,
                            onDistanceMode = vm::setDistanceMode,
                            onLocation = vm::setLocation,
                            onLocationFailed = vm::setLocationUnavailable,
                            onDismissLocationNotice = vm::dismissLocationNotice,
                            onClearFilters = vm::clearFilters,
                            onOpenDetail = vm::openDetail,
                            onCloseDetail = vm::closeDetail,
                            onSyncNow = { vm.syncNow() },
                            onOpenUrl = ::openUrl,
                            onDismissUpdate = { vm.dismissUpdate(it) },
                            batteryExempt = batteryExempt.value,
                            onRequestBatteryExempt = ::requestBatteryExemption,
                        )
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        consumeDetailExtra(intent)
    }

    /** 讀出通知帶來的展覽 id 後從 intent 移除,之後重建 Activity 就不會再讀到。 */
    private fun consumeDetailExtra(intent: Intent?) {
        val id = intent?.getStringExtra(EXTRA_EXHIBITION_ID) ?: return
        intent.removeExtra(EXTRA_EXHIBITION_ID)
        pendingDetailId.value = id
    }

    /**
     * 通知權限只主動問一次(以前每次 onCreate 都問,連旋轉也問)。
     * 之後若被關掉,設定頁會顯示警告和「開啟通知」按鈕。
     */
    private fun askNotificationPermissionOnce() {
        if (Build.VERSION.SDK_INT < 33) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            == PackageManager.PERMISSION_GRANTED
        ) return
        lifecycleScope.launch {
            val store = SettingsStore(applicationContext)
            if (store.current().notifPermissionAsked) return@launch
            store.setNotifPermissionAsked()
            notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    override fun onResume() {
        super.onResume()
        val pm = getSystemService(PowerManager::class.java)
        batteryExempt.value = pm.isIgnoringBatteryOptimizations(packageName)
        // 使用者可能剛從系統設定回來,重算精確鬧鐘狀態;剛授權的話已排好的鬧鐘要改成精確的
        val wasExact = exactAlarmAllowed.value
        exactAlarmAllowed.value = computeExactAlarmAllowed()
        if (!wasExact && exactAlarmAllowed.value) AlarmScheduler.schedule(this)
        notificationsEnabled.value = computeNotificationsEnabled()
        // 錯過了 09:00(手機關機、鬧鐘沒跑)而今天還沒評估過提醒 → 補跑
        vm.catchUpIfNeeded()
    }

    private fun openUrl(url: String) {
        runCatching { startActivity(Intent(Intent.ACTION_VIEW, url.toUri())) }
    }

    /** 系統的「這個 app 的通知」設定頁(使用者關掉通知或拒絕權限後,只能從這裡開回來)。 */
    private fun openNotificationSettings() {
        runCatching {
            startActivity(
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
            )
        }.onFailure {
            runCatching {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    "package:$packageName".toUri()))
            }
        }
    }

    /** 請求把 app 加入省電白名單 —— 三星/小米等激進省電會讓每日提醒整天不跑。 */
    private fun requestBatteryExemption() {
        runCatching {
            startActivity(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    "package:$packageName".toUri())
            )
        }.onFailure {
            runCatching { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
        }
    }

    /**
     * 引導使用者開啟「鬧鐘與提醒」權限。
     * Android 12/12L(API 31–32)的 SCHEDULE_EXACT_ALARM 預設是關的,而 manifest 只在
     * 這個範圍宣告它(33+ 走 USE_EXACT_ALARM 自動授予)。沒開的話提醒會靜默降級成不精確,
     * 可能延後幾分鐘到幾小時——使用者只會覺得「提醒怎麼不準」。
     */
    private fun requestExactAlarmPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        runCatching {
            startActivity(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                "package:$packageName".toUri()))
        }.onFailure {
            runCatching { startActivity(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM)) }
        }
    }
}
