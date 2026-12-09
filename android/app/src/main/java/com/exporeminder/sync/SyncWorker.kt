package com.exporeminder.sync

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.exporeminder.data.SettingsStore
import com.exporeminder.data.SyncRepository
import com.exporeminder.reminder.ReminderEngine
import java.time.ZonedDateTime
import java.util.concurrent.TimeUnit

/** 每日同步 + 提醒評估。就算抓資料失敗,提醒引擎仍會用本地快取跑(斷網也要提醒)。 */
class SyncWorker(context: Context, params: WorkerParameters) :
    CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        SyncRepository(applicationContext).syncAndNotify()
        return Result.success()   // 引擎已用快取跑過,不 retry 轟炸來源
    }

    companion object {
        private const val PERIODIC = "daily-sync"
        const val NOW = "sync-now"

        /** 每天幾點之後算「今天的提醒該發了」(和 09:00 鬧鐘一致)。 */
        private const val DAILY_HOUR = 9

        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<SyncWorker>(24, TimeUnit.HOURS)
                .setConstraints(
                    Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
                )
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                PERIODIC, ExistingPeriodicWorkPolicy.KEEP, request
            )
        }

        /**
         * 立即同步一次。預設 KEEP:已經有一個在跑/排隊就沿用它。以前一律用 REPLACE,
         * 連按「立即同步」或首次啟動時兩邊同時觸發,會把跑到一半的同步取消掉。
         *
         * @param replace 使用者剛改了網址時用:取消還在跑或排隊中的舊同步(它讀的是舊網址),
         *   改排一個新的。
         */
        fun syncNow(context: Context, replace: Boolean = false) {
            WorkManager.getInstance(context).enqueueUniqueWork(
                NOW, if (replace) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP,
                OneTimeWorkRequestBuilder<SyncWorker>().build()
            )
        }

        /**
         * 補跑:已經過了 09:00、還在允許發提醒的時段,而今天還沒評估過(例如手機整晚關機、
         * 09:00 的鬧鐘錯過了)→ 立刻同步+評估一次。開 app、回到 app、開機時呼叫。
         */
        suspend fun catchUpIfNeeded(context: Context) {
            val now = ZonedDateTime.now(SyncRepository.TAIPEI)
            if (now.hour < DAILY_HOUR || ReminderEngine.isQuietTime(now.toLocalTime())) return
            val cfg = SettingsStore(context).current()
            if (cfg.jsonUrl.isEmpty()) return
            if (cfg.lastEvaluatedDate == now.toLocalDate().toString()) return
            syncNow(context)
        }
    }
}
