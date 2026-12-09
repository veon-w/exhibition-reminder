package com.exporeminder.sync

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import com.exporeminder.data.SyncRepository
import java.time.LocalTime
import java.time.ZonedDateTime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 每日 09:00(台北)精確鬧鐘,喚醒後跑同步+提醒評估,再排下一天。
 * WorkManager 的週期任務在三星/小米的激進省電下可能整天不跑,
 * 精確鬧鐘(setExactAndAllowWhileIdle)是 reminder 類 app 的業界標準做法;
 * 兩者並存:鬧鐘為主,WorkManager 週期任務當備援。
 */
object AlarmScheduler {

    private const val REQUEST_CODE = 9001

    fun schedule(context: Context) {
        val am = context.getSystemService(AlarmManager::class.java)
        val now = ZonedDateTime.now(SyncRepository.TAIPEI)
        var next = now.with(LocalTime.of(9, 0))
        if (!next.isAfter(now)) next = next.plusDays(1)
        val pi = pendingIntent(context)
        val at = next.toInstant().toEpochMilli()
        val canExact = Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()
        if (canExact) {
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
        } else {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
        }
    }

    private fun pendingIntent(context: Context): PendingIntent =
        PendingIntent.getBroadcast(
            context, REQUEST_CODE,
            Intent(context, AlarmReceiver::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
}

/** receiver 裡的短工作用;goAsync 給的時間有限,所以每段都要有逾時。 */
private val receiverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

/**
 * 鬧鐘響 → 先用本地資料直接評估提醒(只讀 DB,一秒內完成)→ 再排一個同步工作抓新資料 → 排明天。
 * 以前只丟一個一般的 WorkManager 工作:Doze 期間它要等到維護窗口才跑,09:00 的提醒可能拖到中午。
 */
class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        AlarmScheduler.schedule(app)
        val pending = goAsync()
        receiverScope.launch {
            try {
                withTimeoutOrNull(8_000) { SyncRepository(app).evaluateOnly() }
            } catch (_: Exception) {
                // 評估失敗也要讓下面的同步照排;同步完會再評估一次
            } finally {
                SyncWorker.syncNow(app)
                pending.finish()
            }
        }
    }
}

/** 重開機或 app 更新後鬧鐘會消失:重排;若今天的提醒還沒評估(錯過 09:00)就補跑。 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED &&
            intent.action != Intent.ACTION_MY_PACKAGE_REPLACED
        ) return
        val app = context.applicationContext
        AlarmScheduler.schedule(app)
        val pending = goAsync()
        receiverScope.launch {
            try {
                withTimeoutOrNull(5_000) { SyncWorker.catchUpIfNeeded(app) }
            } catch (_: Exception) {
            } finally {
                pending.finish()
            }
        }
    }
}
