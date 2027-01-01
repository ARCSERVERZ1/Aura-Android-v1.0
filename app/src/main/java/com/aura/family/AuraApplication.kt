package com.aura.family

import android.app.Application
import android.content.Context
import android.provider.Settings
import com.aura.family.background.AuraMonitoringService
import com.aura.family.background.ServiceWatchdogReceiver
import com.aura.family.data.local.AuraDatabase
import com.aura.family.data.preferences.AuraPreferencesRepository
import com.aura.family.data.remote.NetworkModule
import com.aura.family.telemetry.DeviceMetricsCollector
import com.aura.family.telemetry.MqttClientManager
import com.aura.family.telemetry.SimSignalMonitor
import com.aura.family.telemetry.TelemetryManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.util.UUID

class AppContainer(context: Context) {
    val appContext: Context = context.applicationContext

    val preferencesRepository: AuraPreferencesRepository by lazy {
        AuraPreferencesRepository(appContext)
    }

    val database: AuraDatabase by lazy {
        AuraDatabase.getInstance(appContext)
    }

    val simSignalMonitor: SimSignalMonitor by lazy {
        SimSignalMonitor(appContext)
    }

    val deviceMetricsCollector: DeviceMetricsCollector by lazy {
        DeviceMetricsCollector(
            context = appContext,
            simSignalMonitor = simSignalMonitor
        )
    }

    val mqttClientManager: MqttClientManager by lazy {
        val androidId = runCatching {
            Settings.Secure.getString(appContext.contentResolver, Settings.Secure.ANDROID_ID)
        }.getOrNull().orEmpty()
        val suffix = androidId.ifBlank { UUID.randomUUID().toString().replace("-", "") }
        MqttClientManager(deviceIdSuffix = suffix)
    }

    val telemetryManager: TelemetryManager by lazy {
        TelemetryManager(
            context = appContext,
            preferencesRepository = preferencesRepository,
            pendingTelemetryDao = database.pendingTelemetryDao(),
            sentTelemetryDao = database.sentTelemetryDao(),
            metricsCollector = deviceMetricsCollector,
            apiService = NetworkModule.telemetryApiService
        )
    }
}

class AuraApplication : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
        CoroutineScope(Dispatchers.IO).launch {
            val settings = runCatching { container.preferencesRepository.settingsFlow.first() }.getOrNull()
            if (settings?.isOnboardingCompleted == true) {
                ServiceWatchdogReceiver.scheduleNext(applicationContext)
                AuraMonitoringService.startSafely(applicationContext)
            }
        }
    }
}
