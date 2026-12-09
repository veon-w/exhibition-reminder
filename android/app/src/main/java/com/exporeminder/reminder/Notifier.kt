package com.exporeminder.reminder

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.exporeminder.R
import com.exporeminder.ui.MainActivity

class Notifier(private val context: Context) {

    companion object {
        const val CHANNEL_REMINDERS = "reminders"   // R0/R1/R2/R3/R5
        const val CHANNEL_DIGEST = "digest"         // R4 週摘要

        fun createChannels(context: Context) {
            val nm = context.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_REMINDERS, "展覽提醒",
                    NotificationManager.IMPORTANCE_DEFAULT
                ).apply { description = "開展前、開展、閉展倒數、開賣提醒" }
            )
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_DIGEST, "每週摘要",
                    NotificationManager.IMPORTANCE_LOW
                )
            )
        }
    }

    /**
     * 顯示提醒。回傳「是否真的送出」——呼叫端要靠這個決定要不要寫入已發送帳本。
     * 通知權限被拒時這裡會 early return,此時**不能**記帳;否則那則提醒會被永久吃掉,
     * 使用者之後補授權也再也不會收到。
     */
    fun show(c: ReminderEngine.Candidate): Boolean {
        // POST_NOTIFICATIONS 是 API 33 才有的執行期權限;再加上使用者可能在系統設定整個關掉
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return false
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) return false

        val channel = if (c.ruleKey == "R4") CHANNEL_DIGEST else CHANNEL_REMINDERS
        val notifId = (c.ruleKey + c.refKey).hashCode()
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(MainActivity.EXTRA_EXHIBITION_ID, c.exhibitionId)
        }
        val pi = PendingIntent.getActivity(
            context, notifId, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = NotificationCompat.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_stat_expo)
            .setContentTitle(c.title)
            .setContentText(c.message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(c.message))
            .setContentIntent(pi)
            .setAutoCancel(true)
            // 兩條同步路徑(鬧鐘、週期任務)剛好同時評估時,同一則只會更新、不會再響一次
            .setOnlyAlertOnce(true)
            // 安靜時段送出的開賣事件:照發但不出聲、不震動
            .setSilent(c.silent)
        c.ticketUrl?.takeIf { it.startsWith("http") }?.let { url ->
            val ticketPi = PendingIntent.getActivity(
                context, notifId xor 0x5A5A,
                Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            builder.addAction(0, "購票頁", ticketPi)
        }
        NotificationManagerCompat.from(context).notify(notifId, builder.build())
        return true
    }
}
