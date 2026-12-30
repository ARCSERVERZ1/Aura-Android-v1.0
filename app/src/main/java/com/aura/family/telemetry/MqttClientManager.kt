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
    val lastUpdatedAt: String = "",
    val action: String = "ONCE"
) {
    val requestKey: String
        get() = "${targetUser.trim().lowercase()}|${requestSend.trim()}"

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
            if (action.isNotBlank() && !action.equals("ONCE", ignoreCase = true)) {
                put("action", action)
            }
        }
        return if (prettyIndent > 0) obj.toString(prettyIndent) else obj.toString()
    }

    companion object {
        fun parse(rawJson: String): MqttTriggerTag? {
            if (rawJson.isBlank()) return null
            val obj = runCatching { JSONObject(rawJson) }.getOrNull() ?: return null

            // Support canonical snake_case keys plus minor forgiving aliases
            val targetUser = obj.optString("target_user", "")
                .ifBlank { obj.optString("Target user", "") }
                .trim()
            val requestSend = obj.optString("request_send", "")
                .trim()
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
            val action = obj.optString("action", "ONCE").trim().uppercase().ifBlank { "ONCE" }

            return MqttTriggerTag(
                targetUser = targetUser,
                requestSend = requestSend,
                lastRequestUser = lastUser,
                lastRequestSend = lastSend,
                lastRequestStatus = lastStatus,
                lastHttpCode = lastHttpCode,
                lastUpdatedAt = lastUpdatedAt,
                action = action
            )
        }
    }
}

data class MqttDiagnosticsState(
    val status: MqttConnectionStatus = MqttConnectionStatus.DISABLED,
    val brokerUri: String = "",
    val triggerTopic: String = AuraPreferencesRepository.DEFAULT_MQTT_TRIGGER_TOPIC,
    val lastError: String = "",
    val lastConnectedMs: Long = 0L,
    val lastCheckedMs: Long = 0L,
    val lastPublishMs: Long = 0L,
    val lastTagRawJson: String = "",
    val lastTag: MqttTriggerTag? = null,
    val lastTagReceivedMs: Long = 0L,
    val handledCount: Int = 0,
    val liveModeActive: Boolean = false,
    val liveIntervalSeconds: Int = AuraPreferencesRepository.DEFAULT_LIVE_INTERVAL_SECONDS,
    val liveEndsAtMs: Long = 0L,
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
    private var tagListener: ((MqttTriggerTag) -> Unit)? = null

    private val _diagnosticsState = MutableStateFlow(MqttDiagnosticsState())
    val diagnosticsState: StateFlow<MqttDiagnosticsState> = _diagnosticsState.asStateFlow()

    fun setTagListener(listener: ((MqttTriggerTag) -> Unit)?) {
        tagListener = listener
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

    fun updateLiveModeDiagnostics(active: Boolean, intervalSeconds: Int, endsAtMs: Long) {
        _diagnosticsState.update {
            it.copy(
                liveModeActive = active,
                liveIntervalSeconds = intervalSeconds,
                liveEndsAtMs = endsAtMs
            )
        }
    }

    suspend fun syncConnection(settings: AuraSettings) = mutex.withLock {
        val topic = settings.effectiveTriggerTopic
        currentTriggerTopic = topic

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
                triggerTopic = topic
            )
            return@withLock
        }

        val brokerUri = "ssl://${settings.mqttHost}:${settings.mqttPort}"
        val configKey = "$brokerUri|${settings.mqttUsername}|${settings.mqttPassword}|$topic"

        if (client?.isConnected == true && configKey == activeConfigKey) {
            markCheckedNow()
            return@withLock
        }

        disconnectInternal(MqttConnectionStatus.CONNECTING, "", topic)
        activeConfigKey = configKey

        _diagnosticsState.update {
            it.copy(
                status = MqttConnectionStatus.CONNECTING,
                brokerUri = brokerUri,
                triggerTopic = topic,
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
                            subscribeToTriggerTopic(mqttClient, topic)
                            val now = System.currentTimeMillis()
                            _diagnosticsState.update {
                                it.copy(
                                    status = MqttConnectionStatus.CONNECTED,
                                    brokerUri = serverURI ?: brokerUri,
                                    triggerTopic = topic,
                                    lastConnectedMs = now,
                                    lastCheckedMs = now,
                                    lastError = ""
                                )
                            }
                            appendLog(
                                if (reconnect) "RECONNECTED" else "CONNECTED",
                                "Subscribed to $topic (QoS 1)"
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
                        handleIncomingTag(rawPayload)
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
                        triggerTopic = topic,
                        lastError = msg
                    )
                }
                appendLog("ERROR", msg)
            }
        }
    }

    /**
     * Re-subscribes if already connected so EMQX immediately re-delivers the retained JSON tag,
     * and returns the current cached tag if present.
     */
    suspend fun refreshConnectedTag(): Result<String> = withContext(Dispatchers.IO) {
        val active = client
        val topic = currentTriggerTopic
        if (active == null || !active.isConnected) {
            return@withContext Result.failure(IllegalStateException("MQTT not connected"))
        }
        return@withContext try {
            active.subscribe(topic, 1)
            delay(600L)
            markCheckedNow()
            val raw = _diagnosticsState.value.lastTagRawJson
            appendLog("TAG_CHECK", "Refreshed $topic (${if (raw.isBlank()) "empty" else "loaded"})")
            Result.success(raw)
        } catch (ex: Exception) {
            appendLog("ERROR", "Tag refresh failed: ${ex.localizedMessage ?: ex.javaClass.simpleName}")
            Result.failure(ex)
        }
    }

    /**
     * Tests TLS connectivity to EMQX Serverless AND reads the current retained JSON
     * on triggerTopic so you can verify both auth and live tag content anytime.
     */
    suspend fun testConnectionAndReadTag(
        host: String,
        port: Int,
        username: String,
        password: String,
        triggerTopic: String
    ): Result<Pair<String, String>> = withContext(Dispatchers.IO) {
        val cleanHost = host.trim()
            .removePrefix("ssl://")
            .removePrefix("tcp://")
            .removePrefix("wss://")
            .removePrefix("ws://")
            .substringBefore("/")
        val cleanTopic = triggerTopic.trim().trim('/')
            .ifBlank { AuraPreferencesRepository.DEFAULT_MQTT_TRIGGER_TOPIC }

        if (cleanHost.isBlank() || port !in 1..65535) {
            return@withContext Result.failure(IllegalArgumentException("Enter a valid host and port"))
        }
        if (username.isBlank() || password.isBlank()) {
            return@withContext Result.failure(IllegalArgumentException("Enter MQTT username and password"))
        }

        val uri = "ssl://$cleanHost:$port"
        val receivedRaw = AtomicReference<String?>(null)
        var tempClient: MqttClient? = null
        try {
            tempClient = MqttClient(uri, "aura_check_${System.currentTimeMillis()}", MemoryPersistence())
            tempClient.setCallback(object : MqttCallbackExtended {
                override fun connectComplete(reconnect: Boolean, serverURI: String?) = Unit
                override fun connectionLost(cause: Throwable?) = Unit
                override fun messageArrived(topic: String?, message: MqttMessage?) {
                    val raw = message?.payload?.toString(StandardCharsets.UTF_8).orEmpty()
                    receivedRaw.set(raw)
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
            tempClient.subscribe(cleanTopic, 1)
            delay(1_000L)
            tempClient.disconnect(500L)

            val rawTag = receivedRaw.get().orEmpty()
            val pretty = if (rawTag.isNotBlank()) {
                MqttTriggerTag.parse(rawTag)?.toJsonString(prettyIndent = 2) ?: rawTag
            } else {
                ""
            }

            if (pretty.isNotBlank()) {
                _diagnosticsState.update {
                    it.copy(
                        triggerTopic = cleanTopic,
                        lastTagRawJson = pretty,
                        lastTag = MqttTriggerTag.parse(rawTag),
                        lastTagReceivedMs = System.currentTimeMillis(),
                        lastCheckedMs = System.currentTimeMillis()
                    )
                }
            }
            appendLog(
                "TEST_OK",
                "$uri · $cleanTopic ${if (pretty.isBlank()) "(no retained message)" else "(tag read)"}"
            )
            Result.success("Connected to $uri" to pretty)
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
     * Publishes the updated retained JSON tag back to `aura/get-telemetry`.
     * When `guardRequestSend` is set (Step 2 final status update), it skips publishing
     * if another request with a non-empty `target_user` arrived while HTTPS was running.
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

    suspend fun disconnect() = mutex.withLock {
        disconnectInternal(MqttConnectionStatus.DISABLED, "", currentTriggerTopic)
    }

    private fun disconnectInternal(
        newStatus: MqttConnectionStatus,
        errorMessage: String,
        triggerTopic: String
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
                lastError = errorMessage,
                liveModeActive = false,
                liveEndsAtMs = 0L
            )
        }
    }

    private fun subscribeToTriggerTopic(mqttClient: MqttClient, topic: String) {
        try {
            mqttClient.subscribe(topic, 1)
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
            appendLog("TAG_RAW", rawPayload.take(80).ifBlank { "Empty retained payload" })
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

    fun evaluateCurrentTagNow() {
        markCheckedNow()
        val latest = _diagnosticsState.value.lastTag ?: return
        if (latest.targetUser.isNotBlank()) {
            tagListener?.invoke(latest)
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
