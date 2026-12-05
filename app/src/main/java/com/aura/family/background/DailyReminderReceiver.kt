package com.aura.family.background

import android.Manifest
import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.aura.family.AuraApplication
import com.aura.family.MainActivity
import com.aura.family.R
import com.aura.family.data.preferences.AuraPreferencesRepository
import com.aura.family.data.preferences.AuraSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.util.Calendar

class DailyReminderReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val slot = when (intent.action) {
            ACTION_DAILY_REMINDER_1 -> 1
            ACTION_DAILY_REMINDER_2 -> 2
            else -> return
        }

        val appContext = context.applicationContext
        val app = appContext as AuraApplication
        val pendingResult = goAsync()

        val pm = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val wakeLock = pm?.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "Aura:DailyReminderWakeLock"
        )?.apply {
            acquire(10_000L)
        }

        CoroutineScope(Dispatchers.IO).launch {
            try {
                val settings = app.container.preferencesRepository.settingsFlow.first()
                if (!settings.dailyReminderEnabled) {
                    cancelAll(appContext)
                    return@launch
                }

                showReminderNotification(
                    context = appContext,
                    slot = slot,
                    rawMessage = settings.dailyReminderMessage
                )

                val hour = if (slot == 1) settings.dailyReminder1Hour else settings.dailyReminder2Hour
                val minute = if (slot == 1) settings.dailyReminder1Minute else settings.dailyReminder2Minute
                scheduleSlot(appContext, slot, hour, minute, forceNextDay = true)
            } finally {
                try {
                    if (wakeLock?.isHeld == true) {
                        wakeLock.release()
                    }
                } catch (_: Exception) {
                }
                pendingResult.finish()
            }
        }
    }

    companion object {
        private const val ACTION_DAILY_REMINDER_1 = "com.aura.family.ACTION_DAILY_REMINDER_1"
        private const val ACTION_DAILY_REMINDER_2 = "com.aura.family.ACTION_DAILY_REMINDER_2"
        private const val REQUEST_CODE_SLOT_1 = 3001
        private const val REQUEST_CODE_SLOT_2 = 3002

        const val REMINDER_CHANNEL_ID = "aura_daily_reminder_channel"
        private const val NOTIFICATION_BASE_ID = 2000

        fun scheduleAll(context: Context, settings: AuraSettings) {
            val appContext = context.applicationContext
            if (!settings.dailyReminderEnabled) {
                cancelAll(appContext)
                return
            }
            scheduleSlot(
                context = appContext,
                slot = 1,
                hour = settings.dailyReminder1Hour,
                minute = settings.dailyReminder1Minute,
                forceNextDay = false
            )
            scheduleSlot(
                context = appContext,
                slot = 2,
                hour = settings.dailyReminder2Hour,
                minute = settings.dailyReminder2Minute,
                forceNextDay = false
            )
        }

        fun cancelAll(context: Context) {
            val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            alarmManager.cancel(buildPendingIntent(context, 1))
            alarmManager.cancel(buildPendingIntent(context, 2))
        }

        fun showReminderNotification(context: Context, slot: Int, rawMessage: String) {
            createChannel(context)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val granted = ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.POST_NOTIFICATIONS
                ) == PackageManager.PERMISSION_GRANTED
                if (!granted) return
            }

            val message = rawMessage.trim().ifBlank {
                AuraPreferencesRepository.DEFAULT_DAILY_REMINDER_MESSAGE
            }

            val launchIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val contentIntent = PendingIntent.getActivity(
                context,
                NOTIFICATION_BASE_ID + slot,
                launchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val notification = NotificationCompat.Builder(context, REMINDER_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setContentTitle(context.getString(R.string.app_name))
                .setContentText(message)
                .setStyle(NotificationCompat.BigTextStyle().bigText(message))
                .setContentIntent(contentIntent)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_REMINDER)
                .build()

            NotificationManagerCompat.from(context).notify(NOTIFICATION_BASE_ID + slot, notification)
        }

        private fun scheduleSlot(
            context: Context,
            slot: Int,
            hour: Int,
            minute: Int,
            forceNextDay: Boolean
        ) {
            val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val nowMs = System.currentTimeMillis()
            val target = Calendar.getInstance().apply {
                timeInMillis = nowMs
                set(Calendar.HOUR_OF_DAY, hour.coerceIn(0, 23))
                set(Calendar.MINUTE, minute.coerceIn(0, 59))
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
                if (forceNextDay || timeInMillis <= nowMs + 5_000L) {
                    add(Calendar.DAY_OF_YEAR, 1)
                }
            }

            val pendingIntent = buildPendingIntent(context, slot)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && alarmManager.canScheduleExactAlarms()) {
                try {
                    alarmManager.setExactAndAllowWhileIdle(
                        AlarmManager.RTC_WAKEUP,
                        target.timeInMillis,
                        pendingIntent
                    )
                    return
                } catch (_: SecurityException) {
                }
            }
            alarmManager.setAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP,
                target.timeInMillis,
                pendingIntent
            )
        }

        private fun buildPendingIntent(context: Context, slot: Int): PendingIntent {
            val action = if (slot == 1) ACTION_DAILY_REMINDER_1 else ACTION_DAILY_REMINDER_2
            val requestCode = if (slot == 1) REQUEST_CODE_SLOT_1 else REQUEST_CODE_SLOT_2
            val intent = Intent(context, DailyReminderReceiver::class.java).apply {
                this.action = action
            }
            return PendingIntent.getBroadcast(
                context,
                requestCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        private fun createChannel(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val channel = NotificationChannel(
                    REMINDER_CHANNEL_ID,
                    "Aura Daily Reminders",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "Twice-daily check-in reminder notifications."
                }
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                nm?.createNotificationChannel(channel)
            }
        }
    }
}
