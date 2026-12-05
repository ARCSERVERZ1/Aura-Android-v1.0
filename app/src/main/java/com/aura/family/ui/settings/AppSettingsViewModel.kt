package com.aura.family.ui.settings

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.aura.family.background.DailyReminderReceiver
import com.aura.family.data.preferences.AuraPreferencesRepository
import com.aura.family.data.remote.NetworkModule
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class AppSettingsUiState(
    val userName: String = "",
    val baseUrl: String = "",
    val homeEndpoint: String = "/home",
    val nameError: String? = null,
    val urlError: String? = null,
    val isSaving: Boolean = false,
    val dailyReminderEnabled: Boolean = true,
    val dailyReminder1Hour: Int = 10,
    val dailyReminder1Minute: Int = 0,
    val dailyReminder2Hour: Int = 22,
    val dailyReminder2Minute: Int = 0,
    val dailyReminderMessage: String = AuraPreferencesRepository.DEFAULT_DAILY_REMINDER_MESSAGE
) {
    val homeUrlPreview: String
        get() = NetworkModule.buildHomeUrl(baseUrl, homeEndpoint)
            .ifBlank { "Enter a valid URL to preview Home endpoint" }

    val telemetryEndpointPreview: String
        get() = NetworkModule.buildTelemetryEndpoint(baseUrl)
            ?: "Enter a valid URL to preview Telemetry endpoint"
}

class AppSettingsViewModel(
    private val appContext: Context,
    private val preferencesRepository: AuraPreferencesRepository
) : ViewModel() {

    private val _uiState = MutableStateFlow(AppSettingsUiState())
    val uiState: StateFlow<AppSettingsUiState> = _uiState.asStateFlow()

    private val _savedEvents = MutableSharedFlow<String>()
    val savedEvents: SharedFlow<String> = _savedEvents.asSharedFlow()

    init {
        viewModelScope.launch {
            val current = preferencesRepository.settingsFlow.first()
            _uiState.update {
                it.copy(
                    userName = current.userName,
                    baseUrl = current.baseUrl,
                    homeEndpoint = current.homeEndpoint,
                    dailyReminderEnabled = current.dailyReminderEnabled,
                    dailyReminder1Hour = current.dailyReminder1Hour,
                    dailyReminder1Minute = current.dailyReminder1Minute,
                    dailyReminder2Hour = current.dailyReminder2Hour,
                    dailyReminder2Minute = current.dailyReminder2Minute,
                    dailyReminderMessage = current.dailyReminderMessage
                )
            }
        }
    }

    fun updateUserName(name: String) {
        _uiState.update { it.copy(userName = name, nameError = null) }
    }

    fun updateBaseUrl(url: String) {
        _uiState.update { it.copy(baseUrl = url, urlError = null) }
    }

    fun updateHomeEndpoint(endpoint: String) {
        _uiState.update { it.copy(homeEndpoint = endpoint) }
    }

    fun updateDailyReminderEnabled(enabled: Boolean) {
        _uiState.update { it.copy(dailyReminderEnabled = enabled) }
    }

    fun updateDailyReminderTime(slot: Int, hour: Int, minute: Int) {
        _uiState.update { state ->
            if (slot == 1) {
                state.copy(
                    dailyReminder1Hour = hour.coerceIn(0, 23),
                    dailyReminder1Minute = minute.coerceIn(0, 59)
                )
            } else {
                state.copy(
                    dailyReminder2Hour = hour.coerceIn(0, 23),
                    dailyReminder2Minute = minute.coerceIn(0, 59)
                )
            }
        }
    }

    fun updateDailyReminderMessage(message: String) {
        _uiState.update { it.copy(dailyReminderMessage = message) }
    }

    fun resetDailyReminderMessageDefault() {
        _uiState.update {
            it.copy(dailyReminderMessage = AuraPreferencesRepository.DEFAULT_DAILY_REMINDER_MESSAGE)
        }
    }

    fun sendTestDailyReminder() {
        val message = _uiState.value.dailyReminderMessage
        DailyReminderReceiver.showReminderNotification(appContext, 1, message)
        viewModelScope.launch {
            _savedEvents.emit("Test reminder notification sent")
        }
    }

    fun saveSettings() {
        val current = _uiState.value
        val trimmedName = current.userName.trim()
        val normalizedUrl = NetworkModule.normalizeBaseUrl(current.baseUrl)
        val normalizedEndpoint = NetworkModule.normalizeHomeEndpoint(current.homeEndpoint)
        val reminderMsg = current.dailyReminderMessage.trim()
            .ifBlank { AuraPreferencesRepository.DEFAULT_DAILY_REMINDER_MESSAGE }

        var hasError = false
        var nameErr: String? = null
        var urlErr: String? = null

        if (trimmedName.isBlank()) {
            nameErr = "User name cannot be empty"
            hasError = true
        }
        if (!NetworkModule.isValidWebUrl(normalizedUrl)) {
            urlErr = "Enter a valid http:// or https:// domain URL"
            hasError = true
        }

        if (hasError) {
            _uiState.update { it.copy(nameError = nameErr, urlError = urlErr) }
            return
        }

        viewModelScope.launch {
            _uiState.update { it.copy(isSaving = true) }
            preferencesRepository.saveAppSettings(trimmedName, normalizedUrl, normalizedEndpoint)
            preferencesRepository.saveDailyReminderSettings(
                enabled = current.dailyReminderEnabled,
                hour1 = current.dailyReminder1Hour,
                minute1 = current.dailyReminder1Minute,
                hour2 = current.dailyReminder2Hour,
                minute2 = current.dailyReminder2Minute,
                message = reminderMsg
            )
            val updatedSettings = preferencesRepository.settingsFlow.first()
            DailyReminderReceiver.scheduleAll(appContext, updatedSettings)

            _uiState.update {
                it.copy(
                    userName = trimmedName,
                    baseUrl = normalizedUrl,
                    homeEndpoint = normalizedEndpoint,
                    dailyReminderMessage = reminderMsg,
                    isSaving = false
                )
            }
            _savedEvents.emit("Settings & daily reminders saved")
        }
    }

    class Factory(
        private val appContext: Context,
        private val preferencesRepository: AuraPreferencesRepository
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return AppSettingsViewModel(appContext.applicationContext, preferencesRepository) as T
        }
    }
}
