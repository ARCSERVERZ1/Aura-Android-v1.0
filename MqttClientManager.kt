package com.aura.family.telemetry

import com.aura.family.data.preferences.AuraPreferencesRepository
import com.aura.family.data.preferences.AuraSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken
import org.eclipse.paho.client.mqttv3.MqttCallbackExtended
import org.eclipse.paho.client.mqttv3.MqttClient
import org.eclipse.paho.client.mqttv3.MqttConnectOptions
import org.eclipse.paho.client.mqttv3.MqttException
import org.eclipse.paho.client.mqttv3.MqttMessage
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence
import org.json.JSONObject
import java.net.InetAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

enum class MqttConnectionStatus {
    DISABLED,
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    ERROR
}

data class MqttLogEntry(
    val timestampMs: Long,
    val event: String,
    val detail: String
)

data class MqttTriggerTag(
    val targetUser: String = "",
    val requestSend: String = "",
    val lastRequestUser: String = "",
    val lastRequestSend: String = "",
    val lastRequestStatus: String = "",
    val lastHttpCode: Int? = null,
    val lastUpdatedAt: String = ""
) {
    fun toJsonString(prettyIndent: Int = 0): String {
        val obj = JSONObject().apply {
            put("target_user", targetUser)
            put("request_send", requestSend)
            put("last_request_user", lastRequestUser)
            put("last_request_send", lastRequestSend)
            put("last_request_status", lastRequestStatus)
            if (lastHttpCode != null) {
                put("last_http_code", lastHttpCode)
            }
            if (lastUpdatedAt.isNotBlank()) {
                put("last_updated_at", lastUpdatedAt)
            }
        }
        return if (prettyIndent > 0) obj.toString(prettyIndent) else obj.toString()
    }

    companion object {
        fun parse(rawJson: String): MqttTriggerTag? {
            if (rawJson.isBlank()) return null
            val obj = runCatching { JSONObject(rawJson) }.getOrNull() ?: return null

            val targetUser = obj.optString("target_user", "")
                .ifBlank { obj.optString("Target user", "") }
                .trim()
            val requestSend = obj.optString("request_send", "").trim()
            val lastUser = obj.optString("last_request_user", "")
                .ifBlank { obj.optString("last request user", "") }
                .trim()
            val lastSend = obj.optString("last_request_send", "")
                .ifBlank { obj.optString("last request send", "") }
                .trim()
            val lastStatus = obj.optString("last_request_status", "")
                .ifBlank { obj.optString("last request_status", "") }
                .trim()
            val lastHttpCode = if (obj.has("last_http_code") && !obj.isNull("last_http_code")) {
                obj.optInt("last_http_code")
            } else {
                null
            }
            val lastUpdatedAt = obj.optString("last_updated_at", "").trim()

            return MqttTriggerTag(
                targetUser = targetUser,
                requestSend = requestSend,
                lastRequestUser = lastUser,
                lastRequestSend = lastSend,
                lastRequestStatus = lastStatus,
                lastHttpCode = lastHttpCode,
                lastUpdatedAt = lastUpdatedAt
            )
        }
    }
}

data class MqttNotificationTag(
    val targetUser: String = "",
    val targetNotification: String = "",
    val requestSend: String = "",
    val lastStatus: String = "",
    val lastRequestUser: String = "",
    val lastRequestSend: String = "",
    val lastUpdatedAt: String = ""
) {
    fun toJsonString(prettyIndent: Int = 0): String {
        val obj = JSONObject().apply {
            put("target_user", targetUser)
            put("target_notification", targetNotification)
            put("request_send", requestSend)
            put("last_status", lastStatus)
            if (lastRequestUser.isNotBlank()) {
                put("last_request_user", lastRequestUser)
            }
            if (lastRequestSend.isNotBlank()) {
                put("last_request_send", lastRequestSend)
            }
            if (lastUpdatedAt.isNotBlank()) {
                put("last_updated_at", lastUpdatedAt)
            }
        }
        return if (prettyIndent > 0) obj.toString(prettyIndent) else obj.toString()
    }

    companion object {
        fun parse(rawJson: String): MqttNotificationTag? {
            if (rawJson.isBlank()) return null
            val obj = runCatching { JSONObject(rawJson) }.getOrNull() ?: return null

            val targetUser = obj.optString("target_user", "")
                .ifBlank { obj.optString("Target user", "") }
                .trim()
            val targetNotification = obj.optString("target_notification", "")
                .ifBlank { obj.optString("Target-notification", "") }
                .ifBlank { obj.optString("Target-notofcation", "") }
                .ifBlank { obj.optString("target-notification", "") }
                .ifBlank { obj.optString("notification", "") }
                .ifBlank { obj.optString("message", "") }
                .trim()
            val requestSend = obj.optString("request_send", "").trim()
            val lastStatus = obj.optString("last_status", "")
                .ifBlank { obj.optString("Last status", "") }
                .ifBlank { obj.optString("Last sttus", "") }
                .trim()
            val lastUser = obj.optString("last_request_user", "").trim()
            val lastSend = obj.optString("last_request_send", "").trim()
            val lastUpdatedAt = obj.optString("last_updated_at", "").trim()

            return MqttNotificationTag(
                targetUser = targetUser,
                targetNotification = targetNotification,
                requestSend = requestSend,
                lastStatus = lastStatus,
                lastRequestUser = lastUser,
                lastRequestSend = lastSend,
                lastUpdatedAt = lastUpdatedAt
            )
        }
    }
}

data class MqttTestReadResult(
    val summary: String,
    val triggerTagPretty: String,
    val notificationTagPretty: String
)

data class MqttDiagnosticsState(
    val status: MqttConnectionStatus = MqttConnectionStatus.DISABLED,
    val brokerUri: String = "",
    val triggerTopic: String = AuraPreferencesRepository.DEFAULT_MQTT_TRIGGER_TOPIC,
    val notificationTopic: String = AuraPreferencesRepository.DEFAULT_MQTT_NOTIFICATION_TOPIC,
    val lastError: String = "",
    val lastConnectedMs: Long = 0L,
    val lastCheckedMs: Long = 0L,
    val lastPublishMs: Long = 0L,
    val lastTagRawJson: String = "",
    val lastTag: MqttTriggerTag? = null,
    val lastTagReceivedMs: Long = 0L,
    val lastNotificationRawJson: String = "",
    val lastNotificationTag: MqttNotificationTag? = null,
    val lastNotificationReceivedMs: Long = 0L,
    val handledCount: Int = 0,
    val notificationsShownCount: Int = 0,
    val logs: List<MqttLogEntry> = emptyList()
)

class MqttClientManager(
    private val deviceIdSuffix: String
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()

    private var client: MqttClient? = null
    private var activeConfigKey: String? = null
    private var currentTriggerTopic: String = AuraPreferencesRepository.DEFAULT_MQTT_TRIGGER_TOPIC
    private var currentNotificationTopic: String = AuraPreferencesRepository.DEFAULT_MQTT_NOTIFICATION_TOPIC
    private var tagListener: ((MqttTriggerTag) -> Unit)? = null
    private var notificationListener: ((MqttNotificationTag) -> Unit)? = null

    private val _diagnosticsState = MutableStateFlow(MqttDiagnosticsState())
    val diagnosticsState: StateFlow<MqttDiagnosticsState> = _diagnosticsState.asStateFlow()

    fun setTagListener(listener: ((MqttTriggerTag) -> Unit)?) {
        tagListener = listener
    }

    fun setNotificationListener(listener: ((MqttNotificationTag) -> Unit)?) {
        notificationListener = listener
    }

    fun appendLog(event: String, detail: String) {
        val entry = MqttLogEntry(
            timestampMs = System.currentTimeMillis(),
            event = event,
            detail = detail
        )
        _diagnosticsState.update { state ->
            state.copy(logs = (listOf(entry) + state.logs).take(MAX_LOGS))
        }
    }

    fun clearLogs() {
        _diagnosticsState.update { it.copy(logs = emptyList()) }
    }

    fun markCheckedNow() {
        _diagnosticsState.update { it.copy(lastCheckedMs = System.currentTimeMillis()) }
    }

    suspend fun syncConnection(settings: AuraSettings) = mutex.withLock {
        val triggerTopic = settings.effectiveTriggerTopic
        val notifTopic = settings.effectiveNotificationTopic
        currentTriggerTopic = triggerTopic
        currentNotificationTopic = notifTopic

        if (settings.isPrivacyModeEnabled || !settings.mqttEnabled || !settings.isMqttConfigured) {
            val reason = when {
                settings.isPrivacyModeEnabled -> "Privacy Mode ON — disconnected"
                !settings.mqttEnabled -> "MQTT disabled"
                else -> "Enter MQTT username & password in App Settings"
            }
            disconnectInternal(
                newStatus = if (!settings.mqttEnabled || settings.isPrivacyModeEnabled) {
                    MqttConnectionStatus.DISABLED
                } else {
                    MqttConnectionStatus.DISCONNECTED
                },
                errorMessage = if (settings.mqttEnabled && !settings.isPrivacyModeEnabled && !settings.isMqttConfigured) {
                    reason
                } else {
                    ""
                },
                triggerTopic = triggerTopic,
                notificationTopic = notifTopic
            )
            return@withLock
        }

        val brokerUri = "ssl://${settings.mqttHost}:${settings.mqttPort}"
        val configKey = "$brokerUri|${settings.mqttUsername}|${settings.mqttPassword}|$triggerTopic|$notifTopic"

        if (client?.isConnected == true && configKey == activeConfigKey) {
            markCheckedNow()
            return@withLock
        }

        disconnectInternal(MqttConnectionStatus.CONNECTING, "", triggerTopic, notifTopic)
        activeConfigKey = configKey

        _diagnosticsState.update {
            it.copy(
                status = MqttConnectionStatus.CONNECTING,
                brokerUri = brokerUri,
                triggerTopic = triggerTopic,
                notificationTopic = notifTopic,
                lastError = ""
            )
        }
        appendLog("CONNECTING", "$brokerUri · keepAlive 60s")

        withContext(Dispatchers.IO) {
            try {
                val clientId = "aura_${settings.mqttUserSegment}_${deviceIdSuffix.take(8)}"
                val mqttClient = MqttClient(brokerUri, clientId, MemoryPersistence())
                mqttClient.setCallback(object : MqttCallbackExtended {
                    override fun connectComplete(reconnect: Boolean, serverURI: String?) {
                        scope.launch {
                            subscribeToTopics(mqttClient, triggerTopic, notifTopic)
                            val now = System.currentTimeMillis()
                            _diagnosticsState.update {
                                it.copy(
                                    status = MqttConnectionStatus.CONNECTED,
                                    brokerUri = serverURI ?: brokerUri,
                                    triggerTopic = triggerTopic,
                                    notificationTopic = notifTopic,
                                    lastConnectedMs = now,
                                    lastCheckedMs = now,
                                    lastError = ""
                                )
                            }
                            appendLog(
                                if (reconnect) "RECONNECTED" else "CONNECTED",
                                "Subscribed: $triggerTopic & $notifTopic (QoS 1)"
                            )
                        }
                    }

                    override fun connectionLost(cause: Throwable?) {
                        val msg = cause?.localizedMessage ?: "Connection lost — auto-reconnecting"
                        _diagnosticsState.update {
                            it.copy(
                                status = MqttConnectionStatus.DISCONNECTED,
                                lastError = msg
                            )
                        }
                        appendLog("DISCONNECTED", msg)
                    }

                    override fun messageArrived(topicName: String?, message: MqttMessage?) {
                        val rawPayload = message?.payload?.toString(StandardCharsets.UTF_8).orEmpty()
                        when (topicName) {
                            currentNotificationTopic -> handleIncomingNotificationTag(rawPayload)
                            else -> handleIncomingTag(rawPayload)
                        }
                    }

                    override fun deliveryComplete(token: IMqttDeliveryToken?) = Unit
                })

                // Battery-friendly single persistent TLS socket (keepAlive = 60s)
                val options = MqttConnectOptions().apply {
                    userName = settings.mqttUsername
                    password = settings.mqttPassword.toCharArray()
                    isCleanSession = true
                    isAutomaticReconnect = true
                    connectionTimeout = 15
                    keepAliveInterval = 60
                    socketFactory = createTlsSniSocketFactory()
                    sslHostnameVerifier = HttpsURLConnection.getDefaultHostnameVerifier()
                }

                mqttClient.connect(options)
                client = mqttClient
            } catch (ex: Exception) {
                activeConfigKey = null
                val msg = ex.localizedMessage ?: ex.javaClass.simpleName
                _diagnosticsState.update {
                    it.copy(
                        status = MqttConnectionStatus.ERROR,
                        brokerUri = brokerUri,
                        triggerTopic = triggerTopic,
                        notificationTopic = notifTopic,
                        lastError = msg
                    )
                }
                appendLog("ERROR", msg)
            }
        }
    }

    /**
     * Re-subscribes to both topics so EMQX immediately re-delivers the retained JSON tags.
     */
    suspend fun refreshConnectedTags(): Result<Pair<String, String>> = withContext(Dispatchers.IO) {
        val active = client
        val triggerTopic = currentTriggerTopic
        val notifTopic = currentNotificationTopic
        if (active == null || !active.isConnected) {
            return@withContext Result.failure(IllegalStateException("MQTT not connected"))
        }
        return@withContext try {
            active.subscribe(arrayOf(triggerTopic, notifTopic), intArrayOf(1, 1))
            delay(650L)
            markCheckedNow()
            val rawTrigger = _diagnosticsState.value.lastTagRawJson
            val rawNotif = _diagnosticsState.value.lastNotificationRawJson
            appendLog(
                "TAGS_CHECK",
                "Refreshed $triggerTopic (${if (rawTrigger.isBlank()) "empty" else "ok"}) & $notifTopic (${if (rawNotif.isBlank()) "empty" else "ok"})"
            )
            Result.success(rawTrigger to rawNotif)
        } catch (ex: Exception) {
            appendLog("ERROR", "Tag refresh failed: ${ex.localizedMessage ?: ex.javaClass.simpleName}")
            Result.failure(ex)
        }
    }

    /**
     * Tests TLS connectivity to EMQX Serverless AND reads retained JSON from both
     * triggerTopic and notificationTopic.
     */
    suspend fun testConnectionAndReadTags(
        host: String,
        port: Int,
        username: String,
        password: String,
        triggerTopic: String,
        notificationTopic: String
    ): Result<MqttTestReadResult> = withContext(Dispatchers.IO) {
        val cleanHost = host.trim()
            .removePrefix("ssl://")
            .removePrefix("tcp://")
            .removePrefix("wss://")
            .removePrefix("ws://")
            .substringBefore("/")
        val cleanTrigger = triggerTopic.trim().trim('/')
            .ifBlank { AuraPreferencesRepository.DEFAULT_MQTT_TRIGGER_TOPIC }
        val cleanNotif = notificationTopic.trim().trim('/')
            .ifBlank { AuraPreferencesRepository.DEFAULT_MQTT_NOTIFICATION_TOPIC }

        if (cleanHost.isBlank() || port !in 1..65535) {
            return@withContext Result.failure(IllegalArgumentException("Enter a valid host and port"))
        }
        if (username.isBlank() || password.isBlank()) {
            return@withContext Result.failure(IllegalArgumentException("Enter MQTT username and password"))
        }

        val uri = "ssl://$cleanHost:$port"
        val receivedTrigger = AtomicReference<String?>(null)
        val receivedNotif = AtomicReference<String?>(null)
        var tempClient: MqttClient? = null
        try {
            tempClient = MqttClient(uri, "aura_check_${System.currentTimeMillis()}", MemoryPersistence())
            tempClient.setCallback(object : MqttCallbackExtended {
                override fun connectComplete(reconnect: Boolean, serverURI: String?) = Unit
                override fun connectionLost(cause: Throwable?) = Unit
                override fun messageArrived(topic: String?, message: MqttMessage?) {
                    val raw = message?.payload?.toString(StandardCharsets.UTF_8).orEmpty()
                    if (topic == cleanNotif) {
                        receivedNotif.set(raw)
                    } else if (topic == cleanTrigger) {
                        receivedTrigger.set(raw)
                    }
                }
                override fun deliveryComplete(token: IMqttDeliveryToken?) = Unit
            })
            val options = MqttConnectOptions().apply {
                userName = username.trim()
                this.password = password.toCharArray()
                isCleanSession = true
                isAutomaticReconnect = false
                connectionTimeout = 10
                keepAliveInterval = 30
                socketFactory = createTlsSniSocketFactory()
                sslHostnameVerifier = HttpsURLConnection.getDefaultHostnameVerifier()
            }
            tempClient.connect(options)
            tempClient.subscribe(arrayOf(cleanTrigger, cleanNotif), intArrayOf(1, 1))
            delay(1_000L)
            tempClient.disconnect(500L)

            val rawTrigger = receivedTrigger.get().orEmpty()
            val prettyTrigger = if (rawTrigger.isNotBlank()) {
                MqttTriggerTag.parse(rawTrigger)?.toJsonString(prettyIndent = 2) ?: rawTrigger
            } else {
                ""
            }

            val rawNotif = receivedNotif.get().orEmpty()
            val prettyNotif = if (rawNotif.isNotBlank()) {
                MqttNotificationTag.parse(rawNotif)?.toJsonString(prettyIndent = 2) ?: rawNotif
            } else {
                ""
            }

            val now = System.currentTimeMillis()
            _diagnosticsState.update { state ->
                state.copy(
                    triggerTopic = cleanTrigger,
                    notificationTopic = cleanNotif,
                    lastCheckedMs = now,
                    lastTagRawJson = if (prettyTrigger.isNotBlank()) prettyTrigger else state.lastTagRawJson,
                    lastTag = if (rawTrigger.isNotBlank()) MqttTriggerTag.parse(rawTrigger) else state.lastTag,
                    lastTagReceivedMs = if (prettyTrigger.isNotBlank()) now else state.lastTagReceivedMs,
                    lastNotificationRawJson = if (prettyNotif.isNotBlank()) prettyNotif else state.lastNotificationRawJson,
                    lastNotificationTag = if (rawNotif.isNotBlank()) MqttNotificationTag.parse(rawNotif) else state.lastNotificationTag,
                    lastNotificationReceivedMs = if (prettyNotif.isNotBlank()) now else state.lastNotificationReceivedMs
                )
            }
            appendLog(
                "TEST_OK",
                "$uri · trigger=${if (prettyTrigger.isBlank()) "empty" else "ok"}, notif=${if (prettyNotif.isBlank()) "empty" else "ok"}"
            )
            Result.success(
                MqttTestReadResult(
                    summary = "Connected to $uri",
                    triggerTagPretty = prettyTrigger,
                    notificationTagPretty = prettyNotif
                )
            )
        } catch (ex: Exception) {
            val msg = ex.localizedMessage ?: ex.javaClass.simpleName
            appendLog("TEST_FAIL", msg)
            Result.failure(ex)
        } finally {
            try {
                tempClient?.close()
            } catch (_: Exception) {
            }
        }
    }

    /**
     * Publishes updated retained JSON back to `aura/get-telemetry`.
     */
    suspend fun publishTagUpdate(
        updatedTag: MqttTriggerTag,
        guardRequestSend: String? = null
    ): Boolean = withContext(Dispatchers.IO) {
        val activeClient = client ?: return@withContext false
        if (!activeClient.isConnected) return@withContext false

        if (guardRequestSend != null) {
            val latest = _diagnosticsState.value.lastTag
            if (latest != null &&
                latest.targetUser.isNotBlank() &&
                !latest.requestSend.equals(guardRequestSend, ignoreCase = true)
            ) {
                appendLog(
                    "SKIPPED_NEW_REQ",
                    "Kept newer target_user=${latest.targetUser} (${latest.requestSend})"
                )
                return@withContext false
            }
        }

        val json = updatedTag.toJsonString(prettyIndent = 0)
        val pretty = updatedTag.toJsonString(prettyIndent = 2)
        return@withContext try {
            val message = MqttMessage(json.toByteArray(StandardCharsets.UTF_8)).apply {
                qos = 1
                isRetained = true
            }
            activeClient.publish(currentTriggerTopic, message)
            _diagnosticsState.update {
                it.copy(
                    lastPublishMs = System.currentTimeMillis(),
                    lastTagRawJson = pretty,
                    lastTag = updatedTag,
                    handledCount = if (updatedTag.lastRequestStatus.equals("SUCCESS", ignoreCase = true) ||
                        updatedTag.lastRequestStatus.equals("QUEUED_OFFLINE", ignoreCase = true)
                    ) {
                        it.handledCount + 1
                    } else {
                        it.handledCount
                    }
                )
            }
            appendLog(
                "TAG_UPDATED",
                "status=${updatedTag.lastRequestStatus.ifBlank { "OK" }}" +
                    (updatedTag.lastHttpCode?.let { " · HTTP $it" } ?: "")
            )
            true
        } catch (ex: MqttException) {
            val msg = ex.localizedMessage ?: "Publish failed"
            _diagnosticsState.update { it.copy(lastError = msg) }
            appendLog("PUBLISH_ERR", msg)
            false
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Publishes updated retained JSON back to `aura/get-notification` after displaying the notification.
     */
    suspend fun publishNotificationUpdate(
        updatedTag: MqttNotificationTag,
        guardRequestSend: String? = null
    ): Boolean = withContext(Dispatchers.IO) {
        val activeClient = client ?: return@withContext false
        if (!activeClient.isConnected) return@withContext false

        if (guardRequestSend != null) {
            val latest = _diagnosticsState.value.lastNotificationTag
            if (latest != null &&
                latest.targetUser.isNotBlank() &&
                !latest.requestSend.equals(guardRequestSend, ignoreCase = true)
            ) {
                appendLog(
                    "SKIPPED_NEW_NOTIF",
                    "Kept newer notification for ${latest.targetUser}"
                )
                return@withContext false
            }
        }

        val json = updatedTag.toJsonString(prettyIndent = 0)
        val pretty = updatedTag.toJsonString(prettyIndent = 2)
        return@withContext try {
            val message = MqttMessage(json.toByteArray(StandardCharsets.UTF_8)).apply {
                qos = 1
                isRetained = true
            }
            activeClient.publish(currentNotificationTopic, message)
            _diagnosticsState.update {
                it.copy(
                    lastPublishMs = System.currentTimeMillis(),
                    lastNotificationRawJson = pretty,
                    lastNotificationTag = updatedTag,
                    notificationsShownCount = it.notificationsShownCount + 1
                )
            }
            appendLog("NOTIF_CLEARED", updatedTag.lastStatus.ifBlank { "cleared" })
            true
        } catch (ex: MqttException) {
            val msg = ex.localizedMessage ?: "Notification tag publish failed"
            _diagnosticsState.update { it.copy(lastError = msg) }
            appendLog("PUBLISH_ERR", msg)
            false
        } catch (_: Exception) {
            false
        }
    }

    suspend fun disconnect() = mutex.withLock {
        disconnectInternal(
            MqttConnectionStatus.DISABLED,
            "",
            currentTriggerTopic,
            currentNotificationTopic
        )
    }

    private fun disconnectInternal(
        newStatus: MqttConnectionStatus,
        errorMessage: String,
        triggerTopic: String,
        notificationTopic: String
    ) {
        val existing = client
        client = null
        activeConfigKey = null
        if (existing != null) {
            try {
                if (existing.isConnected) {
                    existing.disconnect(500L)
                }
            } catch (_: Exception) {
            }
            try {
                existing.close()
            } catch (_: Exception) {
            }
        }
        _diagnosticsState.update {
            it.copy(
                status = newStatus,
                triggerTopic = triggerTopic,
                notificationTopic = notificationTopic,
                lastError = errorMessage
            )
        }
    }

    private fun subscribeToTopics(
        mqttClient: MqttClient,
        triggerTopic: String,
        notificationTopic: String
    ) {
        try {
            mqttClient.subscribe(arrayOf(triggerTopic, notificationTopic), intArrayOf(1, 1))
        } catch (ex: Exception) {
            val msg = "Subscribe failed: ${ex.localizedMessage ?: ex.javaClass.simpleName}"
            _diagnosticsState.update { it.copy(lastError = msg) }
            appendLog("SUB_ERR", msg)
        }
    }

    private fun handleIncomingTag(rawPayload: String) {
        val parsed = MqttTriggerTag.parse(rawPayload)
        val pretty = parsed?.toJsonString(prettyIndent = 2) ?: rawPayload.trim()
        val now = System.currentTimeMillis()

        _diagnosticsState.update {
            it.copy(
                lastTagRawJson = pretty,
                lastTag = parsed,
                lastTagReceivedMs = now,
                lastCheckedMs = now
            )
        }

        if (parsed == null) {
            appendLog("TAG_RAW", rawPayload.take(80).ifBlank { "Empty trigger payload" })
            return
        }

        val summary = if (parsed.targetUser.isNotBlank()) {
            "target_user=${parsed.targetUser} · req=${parsed.requestSend.ifBlank { "-" }}"
        } else {
            "idle · last=${parsed.lastRequestUser.ifBlank { "-" }} (${parsed.lastRequestStatus.ifBlank { "-" }})"
        }
        appendLog("TAG_READ", summary)

        if (parsed.targetUser.isNotBlank()) {
            tagListener?.invoke(parsed)
        }
    }

    private fun handleIncomingNotificationTag(rawPayload: String) {
        val parsed = MqttNotificationTag.parse(rawPayload)
        val pretty = parsed?.toJsonString(prettyIndent = 2) ?: rawPayload.trim()
        val now = System.currentTimeMillis()

        _diagnosticsState.update {
            it.copy(
                lastNotificationRawJson = pretty,
                lastNotificationTag = parsed,
                lastNotificationReceivedMs = now,
                lastCheckedMs = now
            )
        }

        if (parsed == null) {
            appendLog("NOTIF_RAW", rawPayload.take(80).ifBlank { "Empty notification payload" })
            return
        }

        val summary = if (parsed.targetUser.isNotBlank()) {
            "target=${parsed.targetUser} · msg=${parsed.targetNotification.take(40).ifBlank { "-" }}"
        } else {
            "idle · ${parsed.lastStatus.ifBlank { "-" }}"
        }
        appendLog("NOTIF_READ", summary)

        if (parsed.targetUser.isNotBlank() && parsed.targetNotification.isNotBlank()) {
            notificationListener?.invoke(parsed)
        }
    }

    fun evaluateCurrentTagsNow() {
        markCheckedNow()
        val latestTrigger = _diagnosticsState.value.lastTag
        if (latestTrigger != null && latestTrigger.targetUser.isNotBlank()) {
            tagListener?.invoke(latestTrigger)
        }
        val latestNotif = _diagnosticsState.value.lastNotificationTag
        if (latestNotif != null &&
            latestNotif.targetUser.isNotBlank() &&
            latestNotif.targetNotification.isNotBlank()
        ) {
            notificationListener?.invoke(latestNotif)
        }
    }

    private fun createTlsSniSocketFactory(): SSLSocketFactory {
        val delegate = SSLSocketFactory.getDefault() as SSLSocketFactory
        return object : SSLSocketFactory() {
            private fun configure(socket: Socket): Socket {
                if (socket is SSLSocket) {
                    val params = socket.sslParameters
                    params.endpointIdentificationAlgorithm = "HTTPS"
                    socket.sslParameters = params
                }
                return socket
            }

            override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites
            override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites
            override fun createSocket(): Socket = configure(delegate.createSocket())
            override fun createSocket(s: Socket?, host: String?, port: Int, autoClose: Boolean): Socket =
                configure(delegate.createSocket(s, host, port, autoClose))
            override fun createSocket(host: String?, port: Int): Socket =
                configure(delegate.createSocket(host, port))
            override fun createSocket(
                host: String?,
                port: Int,
                localHost: InetAddress?,
                localPort: Int
            ): Socket = configure(delegate.createSocket(host, port, localHost, localPort))
            override fun createSocket(host: InetAddress?, port: Int): Socket =
                configure(delegate.createSocket(host, port))
            override fun createSocket(
                address: InetAddress?,
                port: Int,
                localAddress: InetAddress?,
                localPort: Int
            ): Socket = configure(delegate.createSocket(address, port, localAddress, localPort))
        }
    }

    companion object {
        private const val MAX_LOGS = 25

        fun isoNow(): String = Instant.now().toString()
    }
}
