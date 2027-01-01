package com.aura.family.background

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import com.aura.family.AuraApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Self-healing watchdog that keeps AuraMonitoringService alive if the user swipes
 * the app away from Recents or the OS reclaims the process for memory/battery.
 */
class ServiceWatchdogReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != ACTION_WATCHDOG_CHECK && action != ACTION_RESTART_SERVICE) return

        val appContext = context.applicationContext
        val pendingResult = goAsync()

        CoroutineScope(Dispatchers.IO).launch {
            try {
                val app = appContext as AuraApplication
                val settings = app.container.preferencesRepository.settingsFlow.first()
                if (!settings.isOnboardingCompleted) return@launch

                // Always keep the periodic watchdog chain armed
                scheduleNext(appContext)

                val isServiceAlive = AuraMonitoringService.diagnosticsState.value.isRunning
                if (!isServiceAlive || action == ACTION_RESTART_SERVICE) {
                    recordRestartAttempt(appContext)
                    AuraMonitoringService.startSafely(appContext)
                }

                // Ensure WorkManager periodic watchdog stays registered as well
                WorkScheduler.schedulePeriodicTelemetry(
                    context = appContext,
                    enabled = settings.isPeriodicEnabled,
                    intervalMinutes = settings.periodicIntervalMinutes
                )
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        const val ACTION_WATCHDOG_CHECK = "com.aura.family.ACTION_SERVICE_WATCHDOG"
        const val ACTION_RESTART_SERVICE = "com.aura.family.ACTION_RESTART_SERVICE"
        private const val REQUEST_WATCHDOG = 2101
        private const val REQUEST_RESTART = 2102
        private const val WATCHDOG_INTERVAL_MS = 10 * 60_000L // 10 minutes

        private const val PREFS_NAME = "aura_watchdog_state"
        private const val KEY_RESTART_COUNT = "restart_count"
        private const val KEY_LAST_RESTART_MS = "last_restart_ms"

        fun scheduleNext(context: Context, delayMs: Long = WATCHDOG_INTERVAL_MS) {
            val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val triggerAt = SystemClock.elapsedRealtime() + delayMs.coerceAtLeast(30_000L)
            val pi = buildPendingIntent(context, ACTION_WATCHDOG_CHECK, REQUEST_WATCHDOG)
            try {
                alarmManager.setAndAllowWhileIdle(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    triggerAt,
                    pi
                )
            } catch (_: SecurityException) {
                alarmManager.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
            }
        }

        fun scheduleImmediateRestart(context: Context, delayMs: Long = 1_500L) {
            val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val triggerAt = SystemClock.elapsedRealtime() + delayMs.coerceAtLeast(500L)
            val pi = buildPendingIntent(context, ACTION_RESTART_SERVICE, REQUEST_RESTART)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && alarmManager.canScheduleExactAlarms()) {
                    alarmManager.setExactAndAllowWhileIdle(
                        AlarmManager.ELAPSED_REALTIME_WAKEUP,
                        triggerAt,
                        pi
                    )
                } else {
                    alarmManager.setAndAllowWhileIdle(
                        AlarmManager.ELAPSED_REALTIME_WAKEUP,
                        triggerAt,
                        pi
                    )
                }
            } catch (_: SecurityException) {
                alarmManager.setAndAllowWhileIdle(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    triggerAt,
                    pi
                )
            }
        }

        fun recordRestartAttempt(context: Context) {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val nextCount = prefs.getInt(KEY_RESTART_COUNT, 0) + 1
            prefs.edit()
                .putInt(KEY_RESTART_COUNT, nextCount)
                .putLong(KEY_LAST_RESTART_MS, System.currentTimeMillis())
                .apply()
        }

        fun getRestartCount(context: Context): Int =
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getInt(KEY_RESTART_COUNT, 0)

        fun getLastRestartMs(context: Context): Long =
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getLong(KEY_LAST_RESTART_MS, 0L)

        private fun buildPendingIntent(
            context: Context,
            action: String,
            requestCode: Int
        ): PendingIntent {
            val intent = Intent(context, ServiceWatchdogReceiver::class.java).apply {
                this.action = action
            }
            return PendingIntent.getBroadcast(
                context,
                requestCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }
    }
}
