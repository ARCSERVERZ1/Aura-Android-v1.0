package com.aura.family.ui.home

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.work.WorkInfo
import com.aura.family.background.AuraMonitoringService
import com.aura.family.background.ServiceDiagnosticsState
import com.aura.family.background.WorkScheduler
import com.aura.family.data.local.PendingTelemetryDao
import com.aura.family.data.local.PendingTelemetryEntity
import com.aura.family.data.local.SentTelemetryDao
import com.aura.family.data.local.SentTelemetryEntity
import com.aura.family.data.preferences.AuraPreferencesRepository
import com.aura.family.data.preferences.AuraSettings
import com.aura.family.telemetry.DualSimStatus
import com.aura.family.telemetry.MqttClientManager
import com.aura.family.telemetry.MqttDiagnosticsState
import com.aura.family.telemetry.SimSignalMonitor
import com.aura.family.telemetry.TelemetryDispatchResult
import com.aura.family.telemetry.TelemetryManager
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class HomeUiState(
    val settings: AuraSettings = AuraSettings(),
    val pendingItems: List<PendingTelemetryEntity> = emptyList(),
    val sentHistory: List<SentTelemetryEntity> = emptyList(),
    val serviceDiagnostics: ServiceDiagnosticsState = ServiceDiagnosticsState(),
    val mqttDiagnostics: MqttDiagnosticsState = MqttDiagnosticsState(),
    val dualSimStatus: DualSimStatus = DualSimStatus(),
    val periodicWorkState: WorkInfo.State? = null,
    val syncWorkState: WorkInfo.State? = null,
    val isSendingSos: Boolean = false
) {
    val userName: String get() = settings.userName
    val baseUrl: String get() = settings.baseUrl
    val homeUrl: String get() = settings.effectiveHomeUrl
    val isPrivacyModeEnabled: Boolean get() = settings.isPrivacyModeEnabled
    val isLiveModeEnabled: Boolean get() = settings.liveModeEnabled && !settings.isPrivacyModeEnabled
    val pendingQueueCount: Int get() = pendingItems.size
}

class HomeViewModel(
    appContext: Context,
    private val preferencesRepository: AuraPreferencesRepository,
    private val pendingTelemetryDao: PendingTelemetryDao,
    private val sentTelemetryDao: SentTelemetryDao,
    private val simSignalMonitor: SimSignalMonitor,
    private val telemetryManager: TelemetryManager,
    private val mqttClientManager: MqttClientManager
) : ViewModel() {

    private val isSendingSos = MutableStateFlow(false)

    private val coreFlow = combine(
        preferencesRepository.settingsFlow,
        pendingTelemetryDao.observeAllPending(),
        sentTelemetryDao.observeLastTen(),
        AuraMonitoringService.diagnosticsState,
        mqttClientManager.diagnosticsState
    ) { settings, pendingItems, sentHistory, serviceDiag, mqttDiag ->
        CoreState(settings, pendingItems, sentHistory, serviceDiag, mqttDiag)
    }

    private val workAndSimFlow = combine(
        simSignalMonitor.dualSimStatus,
        WorkScheduler.observeWorkInfo(appContext, WorkScheduler.PERIODIC_WORK_NAME),
        WorkScheduler.observeWorkInfo(appContext, WorkScheduler.PENDING_SYNC_WORK_NAME),
        isSendingSos
    ) { simStatus, periodicInfo, syncInfo, sending ->
        WorkSimState(simStatus, periodicInfo?.state, syncInfo?.state, sending)
    }

    val uiState: StateFlow<HomeUiState> = combine(coreFlow, workAndSimFlow) { core, extra ->
        HomeUiState(
            settings = core.settings,
            pendingItems = core.pendingItems,
            sentHistory = core.sentHistory,
            serviceDiagnostics = core.serviceDiag,
            mqttDiagnostics = core.mqttDiag,
            dualSimStatus = extra.simStatus,
            periodicWorkState = extra.periodicState,
            syncWorkState = extra.syncState,
            isSendingSos = extra.isSendingSos
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = HomeUiState()
    )

    private val _snackbarMessages = MutableSharedFlow<String>()
    val snackbarMessages: SharedFlow<String> = _snackbarMessages.asSharedFlow()

    fun togglePrivacyMode(context: Context, enabled: Boolean) {
        viewModelScope.launch {
            preferencesRepository.setPrivacyMode(enabled)
            if (!enabled) {
                WorkScheduler.schedulePendingSync(context.applicationContext)
                _snackbarMessages.emit("Privacy Mode disabled — safety monitoring active")
            } else {
                _snackbarMessages.emit("Privacy Mode enabled — location sharing & Live Mode paused")
            }
        }
    }

    fun toggleLiveMode(context: Context, enabled: Boolean) {
        viewModelScope.launch {
            val current = uiState.value.settings
            if (enabled) {
                if (current.isPrivacyModeEnabled) {
                    _snackbarMessages.emit("Turn off Privacy Mode to start Live Mode")
                    return@launch
                }
                AuraMonitoringService.start(context.applicationContext)
                preferencesRepository.setLiveModeEnabled(true)
                _snackbarMessages.emit(
                    "Live Mode ON — HTTPS POST every ${current.liveIntervalSeconds}s (${current.liveAutoStopMinutes}m max)"
                )
            } else {
                preferencesRepository.setLiveModeEnabled(false)
                _snackbarMessages.emit("Live Mode stopped")
            }
        }
    }

    fun refreshMqttTag() {
        viewModelScope.launch {
            val current = uiState.value.settings
            val res = if (uiState.value.mqttDiagnostics.status == com.aura.family.telemetry.MqttConnectionStatus.CONNECTED) {
                mqttClientManager.refreshConnectedTag()
            } else {
                mqttClientManager.testConnectionAndReadTag(
                    host = current.mqttHost,
                    port = current.mqttPort,
                    username = current.mqttUsername,
                    password = current.mqttPassword,
                    triggerTopic = current.effectiveTriggerTopic
                ).map { it.second }
            }
            res.onSuccess { raw ->
                _snackbarMessages.emit(
                    if (raw.isBlank()) "Connected — no retained message on ${current.effectiveTriggerTopic}"
                    else "Loaded latest ${current.effectiveTriggerTopic} tag"
                )
            }.onFailure { err ->
                _snackbarMessages.emit("Tag check failed: ${err.localizedMessage ?: err.javaClass.simpleName}")
            }
        }
    }

    fun clearMqttLogs() {
        mqttClientManager.clearLogs()
        viewModelScope.launch {
            _snackbarMessages.emit("MQTT logs cleared")
        }
    }

    fun sendSosAlert() {
        viewModelScope.launch {
            if (isSendingSos.value) return@launch
            isSendingSos.value = true
            try {
                when (val result = telemetryManager.triggerTelemetry(
                    remarks = "SOS | Emergency Alert",
                    sosFlag = true
                )) {
                    is TelemetryDispatchResult.Sent -> {
                        _snackbarMessages.emit("SOS alert sent to family portal")
                    }
                    is TelemetryDispatchResult.QueuedOffline -> {
                        _snackbarMessages.emit("Offline — SOS alert queued for automatic retry")
                    }
                    TelemetryDispatchResult.BlockedByPrivacyMode -> {
                        _snackbarMessages.emit("Privacy Mode is ON — turn it off to send SOS")
                    }
                    TelemetryDispatchResult.MissingBaseUrl -> {
                        _snackbarMessages.emit("Please configure the Family Portal URL in App Settings")
                    }
                }
            } finally {
                isSendingSos.value = false
            }
        }
    }

    fun flushPendingQueue() {
        viewModelScope.launch {
            if (uiState.value.isPrivacyModeEnabled) {
                _snackbarMessages.emit("Turn off Privacy Mode before syncing queued alerts")
                return@launch
            }
            val synced = telemetryManager.flushPendingQueue()
            _snackbarMessages.emit(
                if (synced) "Offline queue synced" else "Some items failed — will retry online"
            )
        }
    }

    fun clearPendingQueue() {
        viewModelScope.launch {
            pendingTelemetryDao.clearAll()
            _snackbarMessages.emit("Offline queue cleared")
        }
    }

    fun clearSentHistory() {
        viewModelScope.launch {
            sentTelemetryDao.clearAll()
            _snackbarMessages.emit("Sent history cleared")
        }
    }

    fun restartBackgroundService(context: Context) {
        AuraMonitoringService.start(context.applicationContext)
        simSignalMonitor.refreshSubscriptions()
    }

    fun refreshSignals() {
        simSignalMonitor.refreshSubscriptions()
    }

    private data class CoreState(
        val settings: AuraSettings,
        val pendingItems: List<PendingTelemetryEntity>,
        val sentHistory: List<SentTelemetryEntity>,
        val serviceDiag: ServiceDiagnosticsState,
        val mqttDiag: MqttDiagnosticsState
    )

    private data class WorkSimState(
        val simStatus: DualSimStatus,
        val periodicState: WorkInfo.State?,
        val syncState: WorkInfo.State?,
        val isSendingSos: Boolean
    )

    class Factory(
        private val appContext: Context,
        private val preferencesRepository: AuraPreferencesRepository,
        private val pendingTelemetryDao: PendingTelemetryDao,
        private val sentTelemetryDao: SentTelemetryDao,
        private val simSignalMonitor: SimSignalMonitor,
        private val telemetryManager: TelemetryManager,
        private val mqttClientManager: MqttClientManager
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return HomeViewModel(
                appContext = appContext.applicationContext,
                preferencesRepository = preferencesRepository,
                pendingTelemetryDao = pendingTelemetryDao,
                sentTelemetryDao = sentTelemetryDao,
                simSignalMonitor = simSignalMonitor,
                telemetryManager = telemetryManager,
                mqttClientManager = mqttClientManager
            ) as T
        }
    }
}
