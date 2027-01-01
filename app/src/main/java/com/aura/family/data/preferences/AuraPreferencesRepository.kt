package com.aura.family.data.preferences

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.aura.family.data.remote.NetworkModule
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import java.io.IOException

private val Context.auraDataStore: DataStore<Preferences> by preferencesDataStore(name = "aura_preferences")

data class AuraSettings(
    val userName: String = "",
    val baseUrl: String = AuraPreferencesRepository.DEFAULT_BASE_URL,
    val homeEndpoint: String = "/home",
    val isOnboardingCompleted: Boolean = false,
    val showBottomBar: Boolean = true,
    val isPrivacyModeEnabled: Boolean = false,
    val isLowBatteryEnabled: Boolean = true,
    val lowBatteryThreshold: Int = 20,
    val lowBatteryTriggered: Boolean = false,
    val lastLowBatteryAlertPct: Int = -1,
    val isSim1TriggerEnabled: Boolean = true,
    val sim1ThresholdDbm: Int = -105,
    val sim1LastTriggerMs: Long = 0L,
    val isSim2TriggerEnabled: Boolean = false,
    val sim2ThresholdDbm: Int = -105,
    val sim2LastTriggerMs: Long = 0L,
    val isPeriodicEnabled: Boolean = true,
    val periodicIntervalMinutes: Int = 60,
    val lastTelemetrySummary: String = "",
    val dailyReminderEnabled: Boolean = true,
    val dailyReminder1Hour: Int = 10,
    val dailyReminder1Minute: Int = 0,
    val dailyReminder2Hour: Int = 22,
    val dailyReminder2Minute: Int = 0,
    val dailyReminderMessage: String = AuraPreferencesRepository.DEFAULT_DAILY_REMINDER_MESSAGE,
    // EMQX Serverless MQTT control-tag settings (telemetry is strictly HTTPS-only)
    val mqttEnabled: Boolean = false,
    val mqttHost: String = AuraPreferencesRepository.DEFAULT_MQTT_HOST,
    val mqttPort: Int = AuraPreferencesRepository.DEFAULT_MQTT_PORT,
    val mqttUsername: String = "",
    val mqttPassword: String = "",
    val mqttTriggerTopic: String = AuraPreferencesRepository.DEFAULT_MQTT_TRIGGER_TOPIC,
    val mqttNotificationTopic: String = AuraPreferencesRepository.DEFAULT_MQTT_NOTIFICATION_TOPIC,
    val mqttCheckIntervalSeconds: Int = AuraPreferencesRepository.DEFAULT_MQTT_CHECK_INTERVAL_SECONDS,
    val lastMqttRequestKey: String = "",
    val lastMqttNotificationKey: String = ""
) {
    val effectiveHomeUrl: String
        get() = NetworkModule.buildHomeUrl(baseUrl, homeEndpoint)

    val mqttUserSegment: String
        get() = userName.trim().lowercase()
            .replace(Regex("[^a-z0-9_-]"), "_")
            .replace(Regex("_+"), "_")
            .trim('_')
            .ifBlank { "device" }

    val effectiveTriggerTopic: String
        get() = mqttTriggerTopic.trim()
            .trim('/')
            .ifBlank { AuraPreferencesRepository.DEFAULT_MQTT_TRIGGER_TOPIC }

    val effectiveNotificationTopic: String
        get() = mqttNotificationTopic.trim()
            .trim('/')
            .ifBlank { AuraPreferencesRepository.DEFAULT_MQTT_NOTIFICATION_TOPIC }

    val isMqttConfigured: Boolean
        get() = mqttHost.isNotBlank() && mqttPort in 1..65535 &&
            mqttUsername.isNotBlank() && mqttPassword.isNotBlank()
}

class AuraPreferencesRepository(private val context: Context) {

    private object Keys {
        val USER_NAME = stringPreferencesKey("user_name")
        val BASE_URL = stringPreferencesKey("base_url")
        val HOME_ENDPOINT = stringPreferencesKey("home_endpoint")
        val ONBOARDING_COMPLETED = booleanPreferencesKey("onboarding_completed")
        val SHOW_BOTTOM_BAR = booleanPreferencesKey("show_bottom_bar")
        val PRIVACY_MODE_ENABLED = booleanPreferencesKey("privacy_mode_enabled")

        val LOW_BATTERY_ENABLED = booleanPreferencesKey("low_battery_enabled")
        val LOW_BATTERY_THRESHOLD = intPreferencesKey("low_battery_threshold")
        val LOW_BATTERY_TRIGGERED = booleanPreferencesKey("low_battery_triggered")
        val LAST_LOW_BATTERY_ALERT_PCT = intPreferencesKey("last_low_battery_alert_pct")

        val SIM1_TRIGGER_ENABLED = booleanPreferencesKey("sim1_trigger_enabled")
        val SIM1_THRESHOLD_DBM = intPreferencesKey("sim1_threshold_dbm")
        val SIM1_LAST_TRIGGER_MS = longPreferencesKey("sim1_last_trigger_ms")

        val SIM2_TRIGGER_ENABLED = booleanPreferencesKey("sim2_trigger_enabled")
        val SIM2_THRESHOLD_DBM = intPreferencesKey("sim2_threshold_dbm")
        val SIM2_LAST_TRIGGER_MS = longPreferencesKey("sim2_last_trigger_ms")

        val PERIODIC_ENABLED = booleanPreferencesKey("periodic_enabled")
        val PERIODIC_INTERVAL_MINUTES = intPreferencesKey("periodic_interval_minutes")

        val LAST_TELEMETRY_SUMMARY = stringPreferencesKey("last_telemetry_summary")

        val DAILY_REMINDER_ENABLED = booleanPreferencesKey("daily_reminder_enabled")
        val DAILY_REMINDER_1_HOUR = intPreferencesKey("daily_reminder_1_hour")
        val DAILY_REMINDER_1_MINUTE = intPreferencesKey("daily_reminder_1_minute")
        val DAILY_REMINDER_2_HOUR = intPreferencesKey("daily_reminder_2_hour")
        val DAILY_REMINDER_2_MINUTE = intPreferencesKey("daily_reminder_2_minute")
        val DAILY_REMINDER_MESSAGE = stringPreferencesKey("daily_reminder_message")

        val MQTT_ENABLED = booleanPreferencesKey("mqtt_enabled")
        val MQTT_HOST = stringPreferencesKey("mqtt_host")
        val MQTT_PORT = intPreferencesKey("mqtt_port")
        val MQTT_USERNAME = stringPreferencesKey("mqtt_username")
        val MQTT_PASSWORD = stringPreferencesKey("mqtt_password")
        val MQTT_TRIGGER_TOPIC = stringPreferencesKey("mqtt_trigger_topic")
        val MQTT_NOTIFICATION_TOPIC = stringPreferencesKey("mqtt_notification_topic")
        val MQTT_CHECK_INTERVAL_SECONDS = intPreferencesKey("mqtt_check_interval_seconds")
        val LAST_MQTT_REQUEST_KEY = stringPreferencesKey("last_mqtt_request_key")
        val LAST_MQTT_NOTIFICATION_KEY = stringPreferencesKey("last_mqtt_notification_key")
    }

    val settingsFlow: Flow<AuraSettings> = context.auraDataStore.data
        .catch { exception ->
            if (exception is IOException) {
                emit(emptyPreferences())
            } else {
                throw exception
            }
        }
        .map { prefs ->
            AuraSettings(
                userName = prefs[Keys.USER_NAME] ?: "",
                baseUrl = prefs[Keys.BASE_URL]?.takeIf { it.isNotBlank() } ?: DEFAULT_BASE_URL,
                homeEndpoint = prefs[Keys.HOME_ENDPOINT] ?: "/home",
                isOnboardingCompleted = prefs[Keys.ONBOARDING_COMPLETED] ?: false,
                showBottomBar = prefs[Keys.SHOW_BOTTOM_BAR] ?: true,
                isPrivacyModeEnabled = prefs[Keys.PRIVACY_MODE_ENABLED] ?: false,
                isLowBatteryEnabled = prefs[Keys.LOW_BATTERY_ENABLED] ?: true,
                lowBatteryThreshold = (prefs[Keys.LOW_BATTERY_THRESHOLD] ?: 20).coerceIn(1, 99),
                lowBatteryTriggered = prefs[Keys.LOW_BATTERY_TRIGGERED] ?: false,
                lastLowBatteryAlertPct = prefs[Keys.LAST_LOW_BATTERY_ALERT_PCT] ?: -1,
                isSim1TriggerEnabled = prefs[Keys.SIM1_TRIGGER_ENABLED] ?: true,
                sim1ThresholdDbm = (prefs[Keys.SIM1_THRESHOLD_DBM] ?: -105).coerceIn(-120, -50),
                sim1LastTriggerMs = prefs[Keys.SIM1_LAST_TRIGGER_MS] ?: 0L,
                isSim2TriggerEnabled = prefs[Keys.SIM2_TRIGGER_ENABLED] ?: false,
                sim2ThresholdDbm = (prefs[Keys.SIM2_THRESHOLD_DBM] ?: -105).coerceIn(-120, -50),
                sim2LastTriggerMs = prefs[Keys.SIM2_LAST_TRIGGER_MS] ?: 0L,
                isPeriodicEnabled = prefs[Keys.PERIODIC_ENABLED] ?: true,
                periodicIntervalMinutes = (prefs[Keys.PERIODIC_INTERVAL_MINUTES] ?: 60).coerceAtLeast(1),
                lastTelemetrySummary = prefs[Keys.LAST_TELEMETRY_SUMMARY] ?: "",
                dailyReminderEnabled = prefs[Keys.DAILY_REMINDER_ENABLED] ?: true,
                dailyReminder1Hour = (prefs[Keys.DAILY_REMINDER_1_HOUR] ?: 10).coerceIn(0, 23),
                dailyReminder1Minute = (prefs[Keys.DAILY_REMINDER_1_MINUTE] ?: 0).coerceIn(0, 59),
                dailyReminder2Hour = (prefs[Keys.DAILY_REMINDER_2_HOUR] ?: 22).coerceIn(0, 23),
                dailyReminder2Minute = (prefs[Keys.DAILY_REMINDER_2_MINUTE] ?: 0).coerceIn(0, 59),
                dailyReminderMessage = prefs[Keys.DAILY_REMINDER_MESSAGE]
                    ?.takeIf { it.isNotBlank() }
                    ?: DEFAULT_DAILY_REMINDER_MESSAGE,
                mqttEnabled = prefs[Keys.MQTT_ENABLED] ?: false,
                mqttHost = prefs[Keys.MQTT_HOST]?.takeIf { it.isNotBlank() } ?: DEFAULT_MQTT_HOST,
                mqttPort = (prefs[Keys.MQTT_PORT] ?: DEFAULT_MQTT_PORT).coerceIn(1, 65535),
                mqttUsername = prefs[Keys.MQTT_USERNAME] ?: "",
                mqttPassword = prefs[Keys.MQTT_PASSWORD] ?: "",
                mqttTriggerTopic = prefs[Keys.MQTT_TRIGGER_TOPIC]?.takeIf { it.isNotBlank() }
                    ?: DEFAULT_MQTT_TRIGGER_TOPIC,
                mqttNotificationTopic = prefs[Keys.MQTT_NOTIFICATION_TOPIC]?.takeIf { it.isNotBlank() }
                    ?: DEFAULT_MQTT_NOTIFICATION_TOPIC,
                mqttCheckIntervalSeconds = (prefs[Keys.MQTT_CHECK_INTERVAL_SECONDS]
                    ?: DEFAULT_MQTT_CHECK_INTERVAL_SECONDS).coerceIn(5, 300),
                lastMqttRequestKey = prefs[Keys.LAST_MQTT_REQUEST_KEY] ?: "",
                lastMqttNotificationKey = prefs[Keys.LAST_MQTT_NOTIFICATION_KEY] ?: ""
            )
        }

    suspend fun saveOnboarding(userName: String, baseUrl: String) {
        context.auraDataStore.edit { prefs ->
            prefs[Keys.USER_NAME] = userName.trim()
            if (baseUrl.isNotBlank()) {
                prefs[Keys.BASE_URL] = NetworkModule.normalizeBaseUrl(baseUrl)
            }
            if (prefs[Keys.HOME_ENDPOINT] == null) {
                prefs[Keys.HOME_ENDPOINT] = "/home"
            }
            prefs[Keys.ONBOARDING_COMPLETED] = true
        }
    }

    suspend fun saveAppSettings(
        userName: String,
        baseUrl: String,
        homeEndpoint: String,
        showBottomBar: Boolean = true
    ) {
        context.auraDataStore.edit { prefs ->
            prefs[Keys.USER_NAME] = userName.trim()
            prefs[Keys.BASE_URL] = NetworkModule.normalizeBaseUrl(baseUrl)
            prefs[Keys.HOME_ENDPOINT] = NetworkModule.normalizeHomeEndpoint(homeEndpoint)
            prefs[Keys.SHOW_BOTTOM_BAR] = showBottomBar
        }
    }

    suspend fun saveDailyReminderSettings(
        enabled: Boolean,
        hour1: Int,
        minute1: Int,
        hour2: Int,
        minute2: Int,
        message: String
    ) {
        context.auraDataStore.edit { prefs ->
            prefs[Keys.DAILY_REMINDER_ENABLED] = enabled
            prefs[Keys.DAILY_REMINDER_1_HOUR] = hour1.coerceIn(0, 23)
            prefs[Keys.DAILY_REMINDER_1_MINUTE] = minute1.coerceIn(0, 59)
            prefs[Keys.DAILY_REMINDER_2_HOUR] = hour2.coerceIn(0, 23)
            prefs[Keys.DAILY_REMINDER_2_MINUTE] = minute2.coerceIn(0, 59)
            prefs[Keys.DAILY_REMINDER_MESSAGE] = message.trim().ifBlank { DEFAULT_DAILY_REMINDER_MESSAGE }
        }
    }

    suspend fun saveMqttSettings(
        enabled: Boolean,
        host: String,
        port: Int,
        username: String,
        password: String,
        triggerTopic: String,
        notificationTopic: String,
        checkIntervalSeconds: Int
    ) {
        context.auraDataStore.edit { prefs ->
            prefs[Keys.MQTT_ENABLED] = enabled
            prefs[Keys.MQTT_HOST] = host.trim()
                .removePrefix("ssl://")
                .removePrefix("tcp://")
                .removePrefix("wss://")
                .removePrefix("ws://")
                .substringBefore("/")
                .ifBlank { DEFAULT_MQTT_HOST }
            prefs[Keys.MQTT_PORT] = port.coerceIn(1, 65535)
            prefs[Keys.MQTT_USERNAME] = username.trim()
            prefs[Keys.MQTT_PASSWORD] = password
            prefs[Keys.MQTT_TRIGGER_TOPIC] = triggerTopic.trim()
                .trim('/')
                .ifBlank { DEFAULT_MQTT_TRIGGER_TOPIC }
            prefs[Keys.MQTT_NOTIFICATION_TOPIC] = notificationTopic.trim()
                .trim('/')
                .ifBlank { DEFAULT_MQTT_NOTIFICATION_TOPIC }
            prefs[Keys.MQTT_CHECK_INTERVAL_SECONDS] = checkIntervalSeconds.coerceIn(5, 300)
        }
    }

    suspend fun saveLastMqttRequestKey(requestKey: String) {
        context.auraDataStore.edit { prefs ->
            prefs[Keys.LAST_MQTT_REQUEST_KEY] = requestKey
        }
    }

    suspend fun saveLastMqttNotificationKey(notificationKey: String) {
        context.auraDataStore.edit { prefs ->
            prefs[Keys.LAST_MQTT_NOTIFICATION_KEY] = notificationKey
        }
    }

    suspend fun setPrivacyMode(enabled: Boolean) {
        context.auraDataStore.edit { prefs ->
            prefs[Keys.PRIVACY_MODE_ENABLED] = enabled
        }
    }

    suspend fun updateLowBatteryConfig(enabled: Boolean, thresholdPercent: Int) {
        context.auraDataStore.edit { prefs ->
            prefs[Keys.LOW_BATTERY_ENABLED] = enabled
            prefs[Keys.LOW_BATTERY_THRESHOLD] = thresholdPercent.coerceIn(1, 99)
        }
    }

    suspend fun setLowBatteryTriggered(triggered: Boolean) {
        context.auraDataStore.edit { prefs ->
            prefs[Keys.LOW_BATTERY_TRIGGERED] = triggered
            if (!triggered) {
                prefs[Keys.LAST_LOW_BATTERY_ALERT_PCT] = -1
            }
        }
    }

    suspend fun recordLowBatteryAlert(batteryPct: Int) {
        context.auraDataStore.edit { prefs ->
            prefs[Keys.LOW_BATTERY_TRIGGERED] = true
            prefs[Keys.LAST_LOW_BATTERY_ALERT_PCT] = batteryPct.coerceIn(0, 100)
        }
    }

    suspend fun resetLowBatteryAlert() {
        context.auraDataStore.edit { prefs ->
            prefs[Keys.LOW_BATTERY_TRIGGERED] = false
            prefs[Keys.LAST_LOW_BATTERY_ALERT_PCT] = -1
        }
    }

    suspend fun updateSimConfig(slotIndex: Int, enabled: Boolean, thresholdDbm: Int) {
        context.auraDataStore.edit { prefs ->
            val clamped = thresholdDbm.coerceIn(-120, -50)
            if (slotIndex == 0) {
                prefs[Keys.SIM1_TRIGGER_ENABLED] = enabled
                prefs[Keys.SIM1_THRESHOLD_DBM] = clamped
            } else {
                prefs[Keys.SIM2_TRIGGER_ENABLED] = enabled
                prefs[Keys.SIM2_THRESHOLD_DBM] = clamped
            }
        }
    }

    suspend fun recordSimTriggerTime(slotIndex: Int, timestampMs: Long) {
        context.auraDataStore.edit { prefs ->
            if (slotIndex == 0) {
                prefs[Keys.SIM1_LAST_TRIGGER_MS] = timestampMs
            } else {
                prefs[Keys.SIM2_LAST_TRIGGER_MS] = timestampMs
            }
        }
    }

    suspend fun updatePeriodicConfig(enabled: Boolean, intervalMinutes: Int) {
        context.auraDataStore.edit { prefs ->
            prefs[Keys.PERIODIC_ENABLED] = enabled
            prefs[Keys.PERIODIC_INTERVAL_MINUTES] = intervalMinutes.coerceAtLeast(1)
        }
    }

    suspend fun updateLastTelemetrySummary(summary: String) {
        context.auraDataStore.edit { prefs ->
            prefs[Keys.LAST_TELEMETRY_SUMMARY] = summary
        }
    }

    companion object {
        const val DEFAULT_BASE_URL = "https://auraengine.pythonanywhere.com"
        const val DEFAULT_DAILY_REMINDER_MESSAGE = "Aura Time! what's on your mind"
        const val DEFAULT_MQTT_HOST = "n5179195.ala.asia-southeast1.emqxsl.com"
        const val DEFAULT_MQTT_PORT = 8883
        const val DEFAULT_MQTT_TRIGGER_TOPIC = "aura/get-telemetry"
        const val DEFAULT_MQTT_NOTIFICATION_TOPIC = "aura/get-notification"
        const val DEFAULT_MQTT_CHECK_INTERVAL_SECONDS = 30
    }
}
