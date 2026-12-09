package com.exporeminder.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.exporeminder.BuildConfig
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.dataStore by preferencesDataStore(name = "settings")

/**
 * 內建資料網址。填了之後 app 裝好一開就有資料,不必手動貼網址;
 * 留空則維持原行為:第一次開啟強制停在設定頁要求貼網址。
 * 這只是預設值 —— 使用者在設定頁存過自己的網址就以他的為準。
 *
 * 值來自 Gradle 的 expoJsonUrl 屬性(見 app/build.gradle.kts),部署時用
 * `-PexpoJsonUrl=...` 指定即可,不必改這一行:
 * https://raw.githubusercontent.com/<帳號>/<repo>/main/data/exhibitions.json
 */
val DEFAULT_JSON_URL: String = BuildConfig.DEFAULT_JSON_URL

/** app-version.json 和資料檔放在同一個目錄(release.ps1 發佈)。網址不像網址就回 null。 */
fun appVersionUrl(feedUrl: String): String? {
    val trimmed = feedUrl.trim()
    if (!trimmed.startsWith("http://") && !trimmed.startsWith("https://")) return null
    val schemeEnd = trimmed.indexOf("://") + 3
    val lastSlash = trimmed.lastIndexOf('/')
    if (lastSlash < schemeEnd) return null      // 只有網域、沒有路徑:不知道放哪
    return trimmed.substring(0, lastSlash) + "/app-version.json"
}

class SettingsStore(private val context: Context) {

    data class Settings(
        val jsonUrl: String,
        val closingFirstDays: Int,
        val closingSecondDays: Int,
        val lastSyncAt: String,
        val lastGeneratedAt: String,
        val lastSyncError: String,
        val sourceStatus: String,
        val theme: String,           // system | light | dark
        val saleNoticeDays: Int,     // 開賣前 N 天提醒
        val kindPrefs: String,       // 類別順序與顯示,如 "ART:1,EXPO:1,TRADE:0,CONCERT:1"
        val preOpenDays: Int = 1,    // 開展前 N 天提醒(R0);0 = 不提醒
        // 最新版資訊(app-version.json);versionCode 0 = 還不知道
        val latestVersionCode: Int = 0,
        val latestVersionName: String = "",
        val latestVersionUrl: String = "",
        val latestVersionNotes: String = "",
        val versionCheckedDate: String = "",   // 上次查新版的日期(一天最多查一次)
        val dismissedVersionCode: Int = 0,     // 清單頁的新版橫幅被關掉的版本
        val lastEvaluatedDate: String = "",    // 上次在允許時段內評估提醒的日期(補跑用)
        val notifPermissionAsked: Boolean = false,
    ) {
        /** 有比目前安裝的更新的版本(不管橫幅是否被關掉)。 */
        val updateAvailable: Boolean get() = latestVersionCode > BuildConfig.VERSION_CODE
    }

    companion object {
        private val KEY_URL = stringPreferencesKey("json_url")
        private val KEY_R2_FIRST = intPreferencesKey("closing_first_days")
        private val KEY_R2_SECOND = intPreferencesKey("closing_second_days")
        private val KEY_LAST_SYNC = stringPreferencesKey("last_sync_at")
        private val KEY_GENERATED = stringPreferencesKey("last_generated_at")
        private val KEY_SYNC_ERROR = stringPreferencesKey("last_sync_error")
        private val KEY_SOURCE_STATUS = stringPreferencesKey("source_status")
        private val KEY_THEME = stringPreferencesKey("theme")
        private val KEY_SALE_DAYS = intPreferencesKey("sale_notice_days")
        private val KEY_KIND_PREFS = stringPreferencesKey("kind_prefs")
        private val KEY_PRE_OPEN_DAYS = intPreferencesKey("pre_open_days")
        private val KEY_LATEST_CODE = intPreferencesKey("latest_version_code")
        private val KEY_LATEST_NAME = stringPreferencesKey("latest_version_name")
        private val KEY_LATEST_URL = stringPreferencesKey("latest_version_url")
        private val KEY_LATEST_NOTES = stringPreferencesKey("latest_version_notes")
        private val KEY_VERSION_CHECKED = stringPreferencesKey("version_checked_date")
        private val KEY_DISMISSED_CODE = intPreferencesKey("dismissed_version_code")
        private val KEY_LAST_EVALUATED = stringPreferencesKey("last_evaluated_date")
        private val KEY_NOTIF_ASKED = booleanPreferencesKey("notif_permission_asked")
    }

    val settings: Flow<Settings> = context.dataStore.data.map { p ->
        Settings(
            jsonUrl = p[KEY_URL] ?: DEFAULT_JSON_URL,
            closingFirstDays = p[KEY_R2_FIRST] ?: 14,
            closingSecondDays = p[KEY_R2_SECOND] ?: 3,
            lastSyncAt = p[KEY_LAST_SYNC] ?: "",
            lastGeneratedAt = p[KEY_GENERATED] ?: "",
            lastSyncError = p[KEY_SYNC_ERROR] ?: "",
            sourceStatus = p[KEY_SOURCE_STATUS] ?: "",
            theme = p[KEY_THEME] ?: "system",
            saleNoticeDays = p[KEY_SALE_DAYS] ?: 3,
            kindPrefs = p[KEY_KIND_PREFS] ?: "",
            preOpenDays = p[KEY_PRE_OPEN_DAYS] ?: 1,
            latestVersionCode = p[KEY_LATEST_CODE] ?: 0,
            latestVersionName = p[KEY_LATEST_NAME] ?: "",
            latestVersionUrl = p[KEY_LATEST_URL] ?: "",
            latestVersionNotes = p[KEY_LATEST_NOTES] ?: "",
            versionCheckedDate = p[KEY_VERSION_CHECKED] ?: "",
            dismissedVersionCode = p[KEY_DISMISSED_CODE] ?: 0,
            lastEvaluatedDate = p[KEY_LAST_EVALUATED] ?: "",
            notifPermissionAsked = p[KEY_NOTIF_ASKED] ?: false,
        )
    }

    suspend fun current(): Settings = settings.first()

    suspend fun setTheme(theme: String) =
        context.dataStore.edit { it[KEY_THEME] = theme }

    suspend fun setJsonUrl(url: String) =
        context.dataStore.edit { it[KEY_URL] = url.trim() }

    suspend fun setClosingDays(first: Int, second: Int) = context.dataStore.edit {
        it[KEY_R2_FIRST] = first
        it[KEY_R2_SECOND] = second
    }

    suspend fun setSaleNoticeDays(days: Int) =
        context.dataStore.edit { it[KEY_SALE_DAYS] = days }

    suspend fun setPreOpenDays(days: Int) =
        context.dataStore.edit { it[KEY_PRE_OPEN_DAYS] = days }

    suspend fun setKindPrefs(prefs: String) =
        context.dataStore.edit { it[KEY_KIND_PREFS] = prefs }

    suspend fun recordSync(syncAt: String, generatedAt: String, sourceStatus: String, error: String) =
        context.dataStore.edit {
            it[KEY_LAST_SYNC] = syncAt
            if (generatedAt.isNotEmpty()) it[KEY_GENERATED] = generatedAt
            if (sourceStatus.isNotEmpty()) it[KEY_SOURCE_STATUS] = sourceStatus
            it[KEY_SYNC_ERROR] = error
        }

    suspend fun recordLatestVersion(code: Int, name: String, url: String, notes: String, checkedDate: String) =
        context.dataStore.edit {
            it[KEY_LATEST_CODE] = code
            it[KEY_LATEST_NAME] = name
            it[KEY_LATEST_URL] = url
            it[KEY_LATEST_NOTES] = notes
            it[KEY_VERSION_CHECKED] = checkedDate
        }

    /** 查過了但沒拿到(404、格式不對):記下日期,今天不再查;保留上次已知的版本資訊。 */
    suspend fun recordVersionChecked(checkedDate: String) =
        context.dataStore.edit { it[KEY_VERSION_CHECKED] = checkedDate }

    suspend fun dismissUpdate(versionCode: Int) =
        context.dataStore.edit { it[KEY_DISMISSED_CODE] = versionCode }

    suspend fun setLastEvaluatedDate(date: String) =
        context.dataStore.edit { it[KEY_LAST_EVALUATED] = date }

    suspend fun setNotifPermissionAsked() =
        context.dataStore.edit { it[KEY_NOTIF_ASKED] = true }
}
