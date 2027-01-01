package com.aura.family.background

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.aura.family.AuraApplication
import com.aura.family.MainActivity
import com.aura.family.R
import com.aura.family.telemetry.MqttClientManager
import com.aura.family.telemetry.MqttNotificationTag
import com.aura.family.telemetry.MqttTriggerTag
import com.aura.family.telemetry.SimSignalMonitor
import com.aura.family.telemetry.TelemetryDispatchResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock

data class ServiceDiagnosticsState(
    val isRunning: Boolean = false,
    val startedAtMs: Long = 0L,
    val lastHeartbeatMs: Long = 0L,
    val activeSchedulerMode: String = "Stopped",
    val lastPeriodicTickMs: Long = 0L,
    val initialBatteryPct: Int? = null,
    val currentBatteryPct: Int? = null,
    val restartCount: Int = 0,
    val lastWatchdogRestartMs: Long = 0L
)

class AuraMonitoringService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var batteryReceiverRegistered = false
    private var shortIntervalJob: Job? = null
    private var mqttWatchdogJob: Job? = null

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != Intent.ACTION_BATTERY_CHANGED) return
            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
            if (level < 0 || scale <= 0) return

            val batteryPct = ((level * 100) / scale).coerceIn(0, 100)
            val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                status == BatteryManager.BATTERY_STATUS_FULL

            serviceScope.launch {
                handleBatteryUpdate(batteryPct, isCharging)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        val now = System.currentTimeMillis()
        val initialBattery = (application as AuraApplication)
            .container.deviceMetricsCollector.readBatterySnapshot().levelPercent
        _diagnosticsState.value = ServiceDiagnosticsState(
            isRunning = true,
            startedAtMs = now,
            lastHeartbeatMs = now,
            activeSchedulerMode = "Initializing",
            initialBatteryPct = initialBattery,
            currentBatteryPct = initialBattery,
            restartCount = ServiceWatchdogReceiver.getRestartCount(applicationContext),
            lastWatchdogRestartMs = ServiceWatchdogReceiver.getLastRestartMs(applicationContext)
        )
        createNotificationChannel()
        startForegroundWithAppropriateTypes(isPrivacyMode = false)
        ServiceWatchdogReceiver.scheduleNext(applicationContext)
        registerBatteryReceiver()
        observeSettingsAndRunLoop()
        observeMqttTags()
        startBackgroundSensorWatchdog()
        startSimSignalMonitoring()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ServiceWatchdogReceiver.scheduleNext(applicationContext)
        serviceScope.launch {
            val settings = (application as AuraApplication).container.preferencesRepository.settingsFlow.first()
            startForegroundWithAppropriateTypes(isPrivacyMode = settings.isPrivacyModeEnabled)
            WorkScheduler.schedulePeriodicTelemetry(
                context = applicationContext,
                enabled = settings.isOnboardingCompleted && settings.isPeriodicEnabled,
                intervalMinutes = settings.periodicIntervalMinutes
            )
        }
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Keep family-safety monitoring alive even if the app is swiped from Recents
        if (!explicitlyStopped) {
            ServiceWatchdogReceiver.scheduleImmediateRestart(applicationContext, 1_500L)
            ServiceWatchdogReceiver.scheduleNext(applicationContext)
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        shortIntervalJob?.cancel()
        mqttWatchdogJob?.cancel()
        if (batteryReceiverRegistered) {
            try {
                unregisterReceiver(batteryReceiver)
            } catch (_: Exception) {
            }
            batteryReceiverRegistered = false
        }
        val container = (application as AuraApplication).container
        container.simSignalMonitor.stopMonitoring()
        container.mqttClientManager.setTagListener(null)
        container.mqttClientManager.setNotificationListener(null)
        kotlinx.coroutines.runBlocking {
            container.mqttClientManager.disconnect()
        }
        _diagnosticsState.update {
            it.copy(isRunning = false, activeSchedulerMode = "Stopped")
        }
        serviceScope.cancel()
        if (!explicitlyStopped) {
            ServiceWatchdogReceiver.scheduleImmediateRestart(applicationContext, 2_000L)
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startForegroundWithAppropriateTypes(isPrivacyMode: Boolean) {
        val notification = buildNotification(isPrivacyMode)
        val hasLocation = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED || ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED

        val fgType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            if (hasLocation) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION or ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            }
        } else {
            0
        }

        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, fgType)
    }

    private fun startBackgroundSensorWatchdog() {
        val container = (application as AuraApplication).container
        serviceScope.launch {
            while (isActive) {
                val battery = container.deviceMetricsCollector.readBatterySnapshot()
                _diagnosticsState.update {
                    it.copy(
                        lastHeartbeatMs = System.currentTimeMillis(),
                        initialBatteryPct = it.initialBatteryPct ?: battery.levelPercent,
                        currentBatteryPct = battery.levelPercent
                    )
                }

                // Poll battery and SIM signal thresholds as fallback if OS throttles broadcasts/callbacks
                handleBatteryUpdate(battery.levelPercent, battery.isCharging)

                container.simSignalMonitor.refreshSubscriptions()
                val simStatus = container.simSignalMonitor.dualSimStatus.value
                simStatus.sim1.currentDbm?.let { handleSimSignalSample(0, it) }
                simStatus.sim2.currentDbm?.let { handleSimSignalSample(1, it) }

                delay(30_000L)
            }
        }
    }

    private fun observeSettingsAndRunLoop() {
        val container = (application as AuraApplication).container
        val prefsRepo = container.preferencesRepository

        serviceScope.launch {
            prefsRepo.settingsFlow.collectLatest { settings ->
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                nm?.notify(NOTIFICATION_ID, buildNotification(settings.isPrivacyModeEnabled))
            }
        }

        serviceScope.launch {
            prefsRepo.settingsFlow
                .map {
                    Triple(
                        it.isOnboardingCompleted && it.isPeriodicEnabled,
                        it.periodicIntervalMinutes,
                        it.isPrivacyModeEnabled
                    )
                }
                .distinctUntilChanged()
                .collectLatest { (active, intervalMinutes, privacyMode) ->
                    shortIntervalJob?.cancel()
                    WorkScheduler.schedulePeriodicTelemetry(
                        context = applicationContext,
                        enabled = active,
                        intervalMinutes = intervalMinutes
                    )

                    if (!active) {
                        _diagnosticsState.update {
                            it.copy(activeSchedulerMode = "Periodic Disabled (Battery/Signal Active)")
                        }
                        return@collectLatest
                    }

                    if (privacyMode) {
                        _diagnosticsState.update {
                            it.copy(activeSchedulerMode = "Paused (Privacy Mode ON)")
                        }
                        return@collectLatest
                    }

                    if (intervalMinutes < 15) {
                        _diagnosticsState.update {
                            it.copy(
                                activeSchedulerMode = "AlarmManager + Service Loop (every $intervalMinutes min)"
                            )
                        }
                        shortIntervalJob = serviceScope.launch {
                            while (isActive) {
                                delay(15_000L)
                                val elapsedMs = PeriodicAlarmReceiver.msSinceLastPeriodicDispatch(applicationContext)
                                if (elapsedMs >= intervalMinutes * 60_000L) {
                                    PeriodicAlarmReceiver.recordLastPeriodicDispatch(applicationContext)
                                    PeriodicAlarmReceiver.scheduleNext(applicationContext, intervalMinutes)
                                    _diagnosticsState.update {
                                        it.copy(lastPeriodicTickMs = System.currentTimeMillis())
                                    }
                                    container.telemetryManager.triggerTelemetry(
                                        remarks = "PeriodicUpdate | ${intervalMinutes}m",
                                        sosFlag = false
                                    )
                                }
                            }
                        }
                    } else {
                        _diagnosticsState.update {
                            it.copy(
                                activeSchedulerMode = "AlarmManager + WorkManager (every $intervalMinutes min)"
                            )
                        }
                    }
                }
        }
    }

    private data class MqttConnectionKey(
        val enabled: Boolean,
        val privacyMode: Boolean,
        val host: String,
        val port: Int,
        val username: String,
        val password: String,
        val triggerTopic: String,
        val notificationTopic: String,
        val userName: String
    )

    private val mqttTagMutex = kotlinx.coroutines.sync.Mutex()
    private val mqttNotificationMutex = kotlinx.coroutines.sync.Mutex()

    private fun observeMqttTags() {
        val container = (application as AuraApplication).container
        val prefsRepo = container.preferencesRepository
        val mqttManager = container.mqttClientManager

        mqttManager.setTagListener { tag ->
            serviceScope.launch {
                handleIncomingTriggerTag(tag)
            }
        }

        mqttManager.setNotificationListener { notifTag ->
            serviceScope.launch {
                handleIncomingNotificationTag(notifTag)
            }
        }

        // Sync single persistent TLS connection whenever config, topics, userName, or Privacy Mode changes
        serviceScope.launch {
            prefsRepo.settingsFlow
                .map {
                    MqttConnectionKey(
                        enabled = it.mqttEnabled,
                        privacyMode = it.isPrivacyModeEnabled,
                        host = it.mqttHost,
                        port = it.mqttPort,
                        username = it.mqttUsername,
                        password = it.mqttPassword,
                        triggerTopic = it.effectiveTriggerTopic,
                        notificationTopic = it.effectiveNotificationTopic,
                        userName = it.userName
                    )
                }
                .distinctUntilChanged()
                .collectLatest {
                    val latest = prefsRepo.settingsFlow.first()
                    mqttManager.syncConnection(latest)
                }
        }

        // Battery-friendly X-second in-memory tag & connection health watchdog (zero polling reconnects)
        serviceScope.launch {
            prefsRepo.settingsFlow
                .map {
                    Triple(
                        it.mqttEnabled && !it.isPrivacyModeEnabled && it.isMqttConfigured,
                        it.mqttCheckIntervalSeconds,
                        "${it.effectiveTriggerTopic}|${it.effectiveNotificationTopic}"
                    )
                }
                .distinctUntilChanged()
                .collectLatest { (active, checkIntervalSec, _) ->
                    mqttWatchdogJob?.cancel()
                    if (!active) return@collectLatest
                    val delayMs = checkIntervalSec.coerceIn(5, 300) * 1_000L
                    mqttWatchdogJob = serviceScope.launch {
                        while (isActive) {
                            delay(delayMs)
                            val latest = prefsRepo.settingsFlow.first()
                            if (latest.isPrivacyModeEnabled || !latest.mqttEnabled) break
                            mqttManager.syncConnection(latest)
                            mqttManager.evaluateCurrentTagsNow()
                        }
                    }
                }
        }
    }

    private suspend fun handleIncomingTriggerTag(tag: MqttTriggerTag) = mqttTagMutex.withLock {
        val container = (application as AuraApplication).container
        val prefsRepo = container.preferencesRepository
        val mqttManager = container.mqttClientManager
        val settings = prefsRepo.settingsFlow.first()

        val currentUser = settings.userName.trim()
        if (currentUser.isBlank()) return@withLock
        if (!tag.targetUser.equals(currentUser, ignoreCase = true)) {
            return@withLock
        }

        val reqSend = tag.requestSend.ifBlank { MqttClientManager.isoNow() }
        val requestKey = "${currentUser.lowercase()}|$reqSend"
        if (settings.lastMqttRequestKey == requestKey) {
            return@withLock
        }

        // 2-step update: clear target (IN_PROGRESS) -> HTTPS POST -> final status
        prefsRepo.saveLastMqttRequestKey(requestKey)

        if (settings.isPrivacyModeEnabled) {
            mqttManager.appendLog("BLOCKED_PRIVACY", "Skipped HTTPS request for $currentUser")
            mqttManager.publishTagUpdate(
                updatedTag = MqttTriggerTag(
                    targetUser = "",
                    requestSend = "",
                    lastRequestUser = currentUser,
                    lastRequestSend = reqSend,
                    lastRequestStatus = "BLOCKED_PRIVACY_MODE",
                    lastUpdatedAt = MqttClientManager.isoNow()
                ),
                guardRequestSend = tag.requestSend
            )
            return@withLock
        }

        mqttManager.appendLog("MATCHED", "$currentUser · req=$reqSend → sending HTTPS POST")

        // Step 1: Clear target_user & mark IN_PROGRESS immediately
        mqttManager.publishTagUpdate(
            updatedTag = MqttTriggerTag(
                targetUser = "",
                requestSend = "",
                lastRequestUser = currentUser,
                lastRequestSend = reqSend,
                lastRequestStatus = "IN_PROGRESS",
                lastUpdatedAt = MqttClientManager.isoNow()
            )
        )

        // Execute strictly HTTPS POST via existing TelemetryManager
        val result = container.telemetryManager.triggerTelemetry(
            remarks = "MqttRequest | $reqSend",
            sosFlag = false
        )

        val (finalStatus, httpCode) = when (result) {
            is TelemetryDispatchResult.Sent -> "SUCCESS" to result.httpCode
            is TelemetryDispatchResult.QueuedOffline -> "QUEUED_OFFLINE" to null
            TelemetryDispatchResult.BlockedByPrivacyMode -> "BLOCKED_PRIVACY_MODE" to null
            TelemetryDispatchResult.MissingBaseUrl -> "FAILED" to null
        }

        mqttManager.appendLog(
            "HTTPS_$finalStatus",
            if (httpCode != null) "HTTP $httpCode ($currentUser)" else currentUser
        )

        // Step 2: Update final status with race-condition guard (never overwrite a newer target_user)
        mqttManager.publishTagUpdate(
            updatedTag = MqttTriggerTag(
                targetUser = "",
                requestSend = "",
                lastRequestUser = currentUser,
                lastRequestSend = reqSend,
                lastRequestStatus = finalStatus,
                lastHttpCode = httpCode,
                lastUpdatedAt = MqttClientManager.isoNow()
            ),
            guardRequestSend = reqSend
        )
    }

    private suspend fun handleIncomingNotificationTag(tag: MqttNotificationTag) = mqttNotificationMutex.withLock {
        val container = (application as AuraApplication).container
        val prefsRepo = container.preferencesRepository
        val mqttManager = container.mqttClientManager
        val settings = prefsRepo.settingsFlow.first()

        val currentUser = settings.userName.trim()
        if (currentUser.isBlank()) return@withLock
        if (!tag.targetUser.equals(currentUser, ignoreCase = true)) {
            return@withLock
        }

        val message = tag.targetNotification.trim()
        if (message.isBlank()) return@withLock

        val reqSend = tag.requestSend.ifBlank { MqttClientManager.isoNow() }
        val notifKey = "${currentUser.lowercase()}|$reqSend|$message"
        if (settings.lastMqttNotificationKey == notifKey) {
            return@withLock
        }

        prefsRepo.saveLastMqttNotificationKey(notifKey)
        showMqttPushNotification(this, message)
        mqttManager.appendLog("NOTIF_SHOWN", "$currentUser: ${message.take(50)}")

        mqttManager.publishNotificationUpdate(
            updatedTag = MqttNotificationTag(
                targetUser = "",
                targetNotification = "",
                requestSend = "",
                lastStatus = "received and cleared by $currentUser",
                lastRequestUser = currentUser,
                lastRequestSend = reqSend,
                lastUpdatedAt = MqttClientManager.isoNow()
            ),
            guardRequestSend = tag.requestSend
        )
    }

    private fun registerBatteryReceiver() {
        if (!batteryReceiverRegistered) {
            ContextCompat.registerReceiver(
                this,
                batteryReceiver,
                IntentFilter(Intent.ACTION_BATTERY_CHANGED),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            batteryReceiverRegistered = true
        }
    }

    private fun startSimSignalMonitoring() {
        val container = (application as AuraApplication).container
        container.simSignalMonitor.startMonitoring { slotIndex, dbm ->
            serviceScope.launch {
                handleSimSignalSample(slotIndex, dbm)
            }
        }
    }

    private suspend fun handleBatteryUpdate(batteryPct: Int, isCharging: Boolean) {
        _diagnosticsState.update { it.copy(currentBatteryPct = batteryPct) }
        val container = (application as AuraApplication).container
        val prefsRepo = container.preferencesRepository
        val settings = prefsRepo.settingsFlow.first()

        // Reset alert tracking once battery recovers above threshold + 2% (capped at 99%)
        val resetThreshold = (settings.lowBatteryThreshold + 2).coerceAtMost(99)
        if ((settings.lowBatteryTriggered || settings.lastLowBatteryAlertPct != -1) &&
            batteryPct > resetThreshold
        ) {
            prefsRepo.resetLowBatteryAlert()
            return
        }

        if (settings.isPrivacyModeEnabled || !settings.isLowBatteryEnabled) return

        if (batteryPct <= settings.lowBatteryThreshold && !isCharging) {
            val shouldTrigger = settings.lastLowBatteryAlertPct == -1 ||
                batteryPct < settings.lastLowBatteryAlertPct
            if (shouldTrigger) {
                prefsRepo.recordLowBatteryAlert(batteryPct)
                val isCriticalSos = batteryPct < 10
                val remarks = if (isCriticalSos) {
                    "BatteryLowAlert | $batteryPct% (Threshold ${settings.lowBatteryThreshold}%, Critical <10%)"
                } else {
                    "BatteryLowAlert | $batteryPct% (Threshold ${settings.lowBatteryThreshold}%)"
                }
                container.telemetryManager.triggerTelemetry(
                    remarks = remarks,
                    sosFlag = isCriticalSos
                )
            }
        }
    }

    private suspend fun handleSimSignalSample(slotIndex: Int, dbm: Int) {
        val container = (application as AuraApplication).container
        val prefsRepo = container.preferencesRepository
        val settings = prefsRepo.settingsFlow.first()

        if (settings.isPrivacyModeEnabled) return

        val enabled = if (slotIndex == 0) settings.isSim1TriggerEnabled else settings.isSim2TriggerEnabled
        if (!enabled) return

        val threshold = if (slotIndex == 0) settings.sim1ThresholdDbm else settings.sim2ThresholdDbm
        val lastTriggerMs = if (slotIndex == 0) settings.sim1LastTriggerMs else settings.sim2LastTriggerMs

        val now = System.currentTimeMillis()
        if (dbm <= threshold && (now - lastTriggerMs) >= SimSignalMonitor.COOLDOWN_MILLIS) {
            prefsRepo.recordSimTriggerTime(slotIndex, now)
            val simLabel = if (slotIndex == 0) "SIM1" else "SIM2"
            container.telemetryManager.triggerTelemetry(
                remarks = "NetworkLowAlert | $dbm dBm ($simLabel, Threshold $threshold dBm)",
                sosFlag = false
            )
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notification_channel_description)
                setShowBadge(false)
            }
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            nm?.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(isPrivacyMode: Boolean): Notification {
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val contentText = if (isPrivacyMode) {
            getString(R.string.notification_body_privacy)
        } else {
            getString(R.string.notification_body_active)
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(contentText)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
    }

    companion object {
        const val CHANNEL_ID = "aura_monitoring_channel"
        const val MQTT_NOTIF_CHANNEL_ID = "aura_mqtt_notifications_channel"
        const val NOTIFICATION_ID = 1001
        private const val MQTT_NOTIF_BASE_ID = 3000

        private val _diagnosticsState = MutableStateFlow(ServiceDiagnosticsState())
        val diagnosticsState: StateFlow<ServiceDiagnosticsState> = _diagnosticsState.asStateFlow()

        fun showMqttPushNotification(context: Context, message: String) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val channel = NotificationChannel(
                    MQTT_NOTIF_CHANNEL_ID,
                    "Aura Alerts & Messages",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "Notifications received via aura/get-notification."
                }
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                nm?.createNotificationChannel(channel)
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val granted = ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.POST_NOTIFICATIONS
                ) == PackageManager.PERMISSION_GRANTED
                if (!granted) return
            }

            val launchIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val contentIntent = PendingIntent.getActivity(
                context,
                MQTT_NOTIF_BASE_ID,
                launchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val notification = NotificationCompat.Builder(context, MQTT_NOTIF_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setContentTitle(context.getString(R.string.app_name))
                .setContentText(message)
                .setStyle(NotificationCompat.BigTextStyle().bigText(message))
                .setContentIntent(contentIntent)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                .build()

            val notifId = MQTT_NOTIF_BASE_ID + ((System.currentTimeMillis() % 1000L).toInt())
            NotificationManagerCompat.from(context).notify(notifId, notification)
        }

        @Volatile
        private var explicitlyStopped: Boolean = false

        fun start(context: Context) {
            explicitlyStopped = false
            startSafely(context)
        }

        fun startSafely(context: Context) {
            explicitlyStopped = false
            val intent = Intent(context, AuraMonitoringService::class.java)
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (_: Exception) {
                // On Android 12+ background start restrictions, ensure watchdog retries later
                ServiceWatchdogReceiver.scheduleNext(context, 60_000L)
            }
        }

        fun stop(context: Context) {
            explicitlyStopped = true
            context.stopService(Intent(context, AuraMonitoringService::class.java))
        }
    }
}
