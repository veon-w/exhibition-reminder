package com.exporeminder.data

import android.content.Context
import androidx.room.withTransaction
import com.exporeminder.data.db.AppDatabase
import com.exporeminder.data.db.NotificationLogEntity
import com.exporeminder.data.remote.RemoteAppVersion
import com.exporeminder.data.remote.RemoteDoc
import com.exporeminder.data.remote.RemoteSchemaProbe
import com.exporeminder.reminder.Notifier
import com.exporeminder.reminder.ReminderEngine
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.UnknownHostException
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import okhttp3.Cache
import okhttp3.OkHttpClient
import okhttp3.Request

/** HTTP 非 2xx。獨立成型別是為了把 404 和其他錯誤翻成不同的中文說明。 */
class HttpStatusException(val code: Int) : IOException("HTTP $code")

/** 資料檔的 schemaVersion 比這版 app 新:要更新 app 才看得懂。 */
class UnsupportedSchemaException(val version: Int) : IOException("schemaVersion $version")

/**
 * 把同步失敗的原因翻成一句給一般使用者看的中文(設定頁與清單頁的橫幅會顯示)。
 * 以前直接顯示例外的英文原文,收到 APK 的朋友看不懂。
 */
fun friendlySyncError(e: Throwable): String = when (e) {
    is UnsupportedSchemaException -> SyncRepository.ERR_SCHEMA
    is HttpStatusException -> when (e.code) {
        404 -> "找不到資料檔(HTTP 404),請確認網址"
        in 500..599 -> "資料伺服器暫時有問題(HTTP ${e.code}),稍後會再試"
        else -> "資料伺服器回應錯誤(HTTP ${e.code})"
    }
    // 沒網路和主機名稱打錯都是 UnknownHostException,分不出來,兩種都講
    is UnknownHostException -> "連不上資料伺服器(沒有網路,或網址打錯了)"
    is ConnectException, is NoRouteToHostException -> "連不上資料伺服器,請確認網路"
    is InterruptedIOException -> "連線逾時"      // SocketTimeoutException 是它的子類
    is SSLException -> "安全連線失敗"
    is SerializationException, is IllegalArgumentException -> "資料格式無法解析"
    is IOException -> "網路錯誤"
    else -> "同步失敗(${e.javaClass.simpleName})"
}

/**
 * 同步 + 提醒流程:
 * 1. 抓 exhibitions.json(失敗就用本地快取繼續,提醒不能因為斷網停擺)
 * 2. 快照 diff 找「開賣」事件(追蹤中:onSales N→Y、票連結從無到有、新出現指向 udn 的同檔連結)
 * 3. 寫入 DB
 * 4. 提醒引擎全量評估,對照帳本發通知(安靜時段只發開賣事件,而且不出聲)
 * 5. 一天最多一次:讀 app-version.json,有新版就記下來給 UI 提示
 */
class SyncRepository(private val context: Context) {

    companion object {
        val TAIPEI: ZoneId = ZoneId.of("Asia/Taipei")

        const val ERR_SCHEMA = "資料格式已更新,請更新 app"

        /** 整個 process 共用:鬧鐘、週期任務、「立即同步」可能同時觸發,要排隊而不是並行。 */
        private val syncMutex = Mutex()
        private val evalMutex = Mutex()

        /**
         * 同一個網址剛成功抓過(例如首次啟動時週期任務和 syncNow 同時跑)就不再重抓。
         * 只看同一個網址:使用者剛改了網址,不管多近都要抓新的,否則會一直顯示舊網址的資料。
         */
        @Volatile private var lastFetchOk: Pair<String, Long>? = null
        private const val REFETCH_GAP_MS = 60_000L

        @Volatile private var sharedClient: OkHttpClient? = null

        private fun client(context: Context): OkHttpClient = sharedClient ?: synchronized(this) {
            sharedClient ?: OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                // raw.githubusercontent 有 ETag:資料沒變時只回 304,不必每次重載 600 KB
                .cache(Cache(File(context.cacheDir, "http"), 10L * 1024 * 1024))
                .build().also { sharedClient = it }
        }
    }

    private val db = AppDatabase.get(context)
    private val settings = SettingsStore(context)
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun syncAndNotify(): Result<String> = syncMutex.withLock {
        val cfg = settings.current()
        var fetchError = ""
        var schemaTooNew = false
        var saleEvents = emptyList<ReminderEngine.SaleEvent>()
        val now = ZonedDateTime.now(TAIPEI)

        val recentlyFetched = lastFetchOk?.let { (url, at) ->
            url == cfg.jsonUrl && System.currentTimeMillis() - at < REFETCH_GAP_MS
        } == true
        if (cfg.jsonUrl.isNotEmpty() && !recentlyFetched) {
            try {
                val doc = fetch(cfg.jsonUrl)
                android.util.Log.i("ExpoSync", "fetched ${doc.exhibitions.size} items, generatedAt=${doc.generatedAt}")
                saleEvents = detectSaleEvents(doc)
                persist(doc)
                settings.recordSync(
                    syncAt = now.toLocalDateTime().withNano(0).toString(),
                    generatedAt = doc.generatedAt,
                    sourceStatus = doc.sourceStatus.entries.joinToString(", ") { "${it.key}=${it.value}" },
                    error = "",
                )
                lastFetchOk = cfg.jsonUrl to System.currentTimeMillis()
            } catch (e: CancellationException) {
                throw e     // WorkManager 取消工作時不能把它當成同步失敗吞掉
            } catch (e: Exception) {
                android.util.Log.e("ExpoSync", "sync failed: ${e.javaClass.simpleName}")
                schemaTooNew = e is UnsupportedSchemaException
                fetchError = friendlySyncError(e)
                settings.recordSync(
                    syncAt = now.toLocalDateTime().withNano(0).toString(),
                    generatedAt = "", sourceStatus = "", error = fetchError,
                )
            }
            // 抓到資料,或資料格式比 app 新(這時最需要知道有沒有新版)才查新版
            if (fetchError.isEmpty() || schemaTooNew) {
                checkAppVersion(cfg, now.toLocalDate(), force = schemaTooNew)
            }
        }

        evaluateAndFire(saleEvents, settings.current(), now)
        if (fetchError.isEmpty()) Result.success("ok") else Result.failure(Exception(fetchError))
    }

    /**
     * 只用本地資料評估提醒,不連網。給 09:00 鬧鐘用:Doze 期間網路工作可能被延後好幾小時,
     * 日期類提醒不該跟著等(資料是昨天同步的,對日期規則已經夠用)。
     */
    suspend fun evaluateOnly() {
        evaluateAndFire(emptyList(), settings.current(), ZonedDateTime.now(TAIPEI))
    }

    private fun fetch(url: String): RemoteDoc {
        client(context).newCall(Request.Builder().url(url).build()).execute().use { resp ->
            if (!resp.isSuccessful) throw HttpStatusException(resp.code)
            val body = resp.body?.string() ?: throw IOException("empty body")
            // 先只看版本:格式比 app 新時,完整解析多半會先因為欄位對不上而失敗,
            // 使用者就只會看到「格式錯誤」而不是「請更新 app」
            val version = runCatching { json.decodeFromString<RemoteSchemaProbe>(body).schemaVersion }
                .getOrDefault(-1)
            if (version > 1) throw UnsupportedSchemaException(version)
            return json.decodeFromString<RemoteDoc>(body)
        }
    }

    /** app-version.json:一天最多查一次;任何失敗(含 404)都安靜略過,保留上次已知的版本。 */
    private suspend fun checkAppVersion(cfg: SettingsStore.Settings, today: LocalDate, force: Boolean) {
        if (!force && cfg.versionCheckedDate == today.toString()) return
        val url = appVersionUrl(cfg.jsonUrl) ?: return
        try {
            client(context).newCall(Request.Builder().url(url).build()).execute().use { resp ->
                if (!resp.isSuccessful) {
                    settings.recordVersionChecked(today.toString())
                    return
                }
                val v = json.decodeFromString<RemoteAppVersion>(resp.body?.string() ?: "")
                settings.recordLatestVersion(
                    code = v.versionCode, name = v.versionName, url = v.url.trim(),
                    notes = v.notes, checkedDate = today.toString(),
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: SerializationException) {
            settings.recordVersionChecked(today.toString())   // 檔案壞了:今天別再試
        } catch (e: Exception) {
            // 網路問題:不記日期,下次同步再試
        }
    }

    /** 快照 diff:必須在寫入新資料「之前」做,舊狀態才還在。 */
    private suspend fun detectSaleEvents(doc: RemoteDoc): List<ReminderEngine.SaleEvent> {
        val followedIds = db.followDao().unmutedIds().toSet()
        if (followedIds.isEmpty()) return emptyList()

        val old = db.exhibitionDao().all().associateBy { it.id }
        val oldLinks = db.suggestedLinkDao().all()
            .map { it.idA to it.idB }.toSet()
        val newById = doc.exhibitions.associateBy { it.id }
        val events = mutableListOf<ReminderEngine.SaleEvent>()

        for (id in followedIds) {
            val prev = old[id] ?: continue
            val cur = newById[id] ?: continue
            // 只認 N→Y:UNKNOWN(詳情頁抓失敗)恢復成 Y 不算開賣,避免誤報
            val turnedOnSale = prev.onSales == "N" && cur.onSales == "Y"
            val gotTicketUrl = prev.ticketUrl.isEmpty() && cur.ticketUrl.isNotEmpty()
            if (turnedOnSale || gotTicketUrl) {
                events += ReminderEngine.SaleEvent(
                    exhibition = cur.toEntity(),
                    signature = "onsale",
                    ticketUrl = cur.ticketUrl,
                )
            }
        }
        // 追蹤中的展出現「新的」指向 udn 的同檔建議連結 → 視為開賣
        for (link in doc.suggestedLinks) {
            if ((link.idA to link.idB) in oldLinks) continue
            val (mine, other) = when {
                link.idA in followedIds && link.idB.startsWith("udn:") -> link.idA to link.idB
                link.idB in followedIds && link.idA.startsWith("udn:") -> link.idB to link.idA
                else -> continue
            }
            val myEx = newById[mine] ?: continue
            val udnEx = newById[other] ?: continue
            // udn 那檔若還沒開賣,訊息要講「何時開賣」而不是「售票中」
            val saleHint = udnEx.saleStartAt
                ?.let { runCatching { java.time.LocalDateTime.parse(it) }.getOrNull() }
                ?.takeIf { it.toLocalDate() >= LocalDate.now(TAIPEI) }
            events += ReminderEngine.SaleEvent(
                exhibition = myEx.toEntity(),
                signature = "link:$other",
                ticketUrl = udnEx.ticketUrl,
                viaTitle = udnEx.title,
                saleTimeText = saleHint?.format(
                    java.time.format.DateTimeFormatter.ofPattern("MM/dd HH:mm")),
            )
        }
        return events
    }

    /**
     * 寫入新資料:upsert、刪掉 feed 已沒有(且沒被追蹤)的、換掉建議連結,包在同一個交易裡。
     * 「該刪哪些」在 Kotlin 端算好再分批刪 —— 以前用 NOT IN 一次帶入整份 feed 的 id,
     * feed 超過 999 筆時 Android 8–11 會整次同步失敗。
     */
    private suspend fun persist(doc: RemoteDoc) {
        val dao = db.exhibitionDao()
        db.withTransaction {
            dao.upsertAll(doc.exhibitions.map { it.toEntity() })
            val keep = doc.exhibitions.mapTo(HashSet()) { it.id }
            dao.allIds().filterNot { it in keep }.chunked(500).forEach { dao.deleteUnfollowed(it) }
            db.suggestedLinkDao().replaceAll(doc.suggestedLinks.map { it.toEntity() })
        }
    }

    private suspend fun evaluateAndFire(
        saleEvents: List<ReminderEngine.SaleEvent>,
        cfg: SettingsStore.Settings,
        now: ZonedDateTime,
    ): Unit = evalMutex.withLock {
        val engine = ReminderEngine(
            cfg.closingFirstDays.toLong(), cfg.closingSecondDays.toLong(),
            cfg.saleNoticeDays.toLong(), cfg.preOpenDays.toLong(),
        )
        val today = now.toLocalDate()
        val quiet = ReminderEngine.isQuietTime(now.toLocalTime())
        val followed = db.exhibitionDao().followed()
        val logDao = db.notificationLogDao()
        val sent = logDao.all().mapTo(HashSet()) { it.ruleKey to it.refKey }
        val notifier = Notifier(context)

        val candidates = engine.evaluate(
            today, followed, saleEvents,
            alreadySent = { r, k -> (r to k) in sent },
            quiet = quiet,
        )
        for (c in candidates) {
            if ((c.ruleKey to c.refKey) in sent) continue
            // 只有真的送出才記帳。權限被拒時 show() 回 false,不記帳 → 補授權後還會補發。
            if (notifier.show(c)) {
                logDao.insert(NotificationLogEntity(c.ruleKey, c.refKey, today.toString()))
                sent += c.ruleKey to c.refKey
                // 當天也命中、但被這則取代的低優先規則:一併記帳,之後不再補發
                for ((r, k) in c.supersedes) {
                    logDao.insert(NotificationLogEntity(r, k, today.toString()))
                    sent += r to k
                }
            }
        }
        if (!quiet) {
            settings.setLastEvaluatedDate(today.toString())
        }
    }
}
