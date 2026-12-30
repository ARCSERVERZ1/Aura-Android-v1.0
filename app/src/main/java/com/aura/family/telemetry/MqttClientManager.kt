package com.aura.family.telemetry

import com.aura.family.data.preferences.AuraSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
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
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

sealed class MqttCommand {
    data class GetTelemetry(val requestId: String?) : MqttCommand()
    data class StartLive(
        val requestId: String?,
        val intervalSeconds: Int?,
        val durationMinutes: Int?
    ) : MqttCommand()
    data class StopLive(val requestId: String?) : MqttCommand()
    data class Ping(val requestId: String?) : MqttCommand()
}

enum class MqttConnectionStatus {
    DISABLED,
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    ERROR
}

data class MqttDiagnosticsState(
    val status: MqttConnectionStatus = MqttConnectionStatus.DISABLED,
    val brokerUri: String = "",
    val baseTopic: String = "",
    val lastError: String = "",
    val lastConnectedMs: Long = 0L,
    val lastPublishMs: Long = 0L,
    val lastPublishTopic: String = "",
    val lastCommand: String = "",
    val lastCommandMs: Long = 0L,
    val publishedCount: Int = 0,
    val liveModeActive: Boolean = false,
    val liveIntervalSeconds: Int = 5,
    val liveEndsAtMs: Long = 0L
)

class MqttClientManager(
    private val deviceIdSuffix: String
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()

    private var client: MqttClient? = null
    private var activeConfigKey: String? = null
    private var currentBaseTopic: String = "aura/device"
    private var commandListener: ((MqttCommand) -> Unit)? = null

    private val _diagnosticsState = MutableStateFlow(MqttDiagnosticsState())
    val diagnosticsState: StateFlow<MqttDiagnosticsState> = _diagnosticsState.asStateFlow()

    fun setCommandListener(listener: ((MqttCommand) -> Unit)?) {
        commandListener = listener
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
        if (settings.isPrivacyModeEnabled || !settings.mqttEnabled || !settings.isMqttConfigured) {
            disconnectInternal(
                newStatus = if (!settings.mqttEnabled || settings.isPrivacyModeEnabled) {
                    MqttConnectionStatus.DISABLED
                } else {
                    MqttConnectionStatus.DISCONNECTED
                },
                errorMessage = if (settings.mqttEnabled && !settings.isPrivacyModeEnabled && !settings.isMqttConfigured) {
                    "Enter MQTT username and password in App Settings"
                } else {
                    ""
                }
            )
            return@withLock
        }

        val brokerUri = "ssl://${settings.mqttHost}:${settings.mqttPort}"
        val baseTopic = settings.mqttBaseTopic
        val configKey = "$brokerUri|${settings.mqttUsername}|${settings.mqttPassword}|$baseTopic"

        if (client?.isConnected == true && configKey == activeConfigKey) {
            return@withLock
        }

        disconnectInternal(MqttConnectionStatus.CONNECTING, "")
        activeConfigKey = configKey
        currentBaseTopic = baseTopic

        _diagnosticsState.update {
            it.copy(
                status = MqttConnectionStatus.CONNECTING,
                brokerUri = brokerUri,
                baseTopic = baseTopic,
                lastError = ""
            )
        }

        withContext(Dispatchers.IO) {
            try {
                val clientId = "aura_${settings.mqttUserSegment}_${deviceIdSuffix.take(8)}"
                val mqttClient = MqttClient(brokerUri, clientId, MemoryPersistence())
                mqttClient.setCallback(object : MqttCallbackExtended {
                    override fun connectComplete(reconnect: Boolean, serverURI: String?) {
                        scope.launch {
                            subscribeToCommands(mqttClient, baseTopic)
                            publishStatusInternal(
                                targetClient = mqttClient,
                                baseTopic = baseTopic,
                                online = true,
                                liveMode = _diagnosticsState.value.liveModeActive
                            )
                            _diagnosticsState.update {
                                it.copy(
                                    status = MqttConnectionStatus.CONNECTED,
                                    brokerUri = serverURI ?: brokerUri,
                                    baseTopic = baseTopic,
                                    lastConnectedMs = System.currentTimeMillis(),
                                    lastError = ""
                                )
                            }
                        }
                    }

                    override fun connectionLost(cause: Throwable?) {
                        _diagnosticsState.update {
                            it.copy(
                                status = MqttConnectionStatus.DISCONNECTED,
                                lastError = cause?.localizedMessage ?: "Connection lost — reconnecting"
                            )
                        }
                    }

                    override fun messageArrived(topic: String?, message: MqttMessage?) {
                        val rawPayload = message?.payload?.toString(StandardCharsets.UTF_8).orEmpty()
                        handleIncomingCommand(rawPayload)
                    }

                    override fun deliveryComplete(token: IMqttDeliveryToken?) = Unit
                })

                val options = MqttConnectOptions().apply {
                    userName = settings.mqttUsername
                    password = settings.mqttPassword.toCharArray()
                    isCleanSession = true
                    isAutomaticReconnect = true
                    connectionTimeout = 15
                    keepAliveInterval = 60
                    socketFactory = createTlsSniSocketFactory()
                    sslHostnameVerifier = HttpsURLConnection.getDefaultHostnameVerifier()
                    val willJson = JSONObject().apply {
                        put("online", false)
                        put("live_mode", false)
                    }.toString()
                    setWill(
                        "$baseTopic/status",
                        willJson.toByteArray(StandardCharsets.UTF_8),
                        1,
                        true
                    )
                }

                mqttClient.connect(options)
                client = mqttClient
            } catch (ex: Exception) {
                activeConfigKey = null
                _diagnosticsState.update {
                    it.copy(
                        status = MqttConnectionStatus.ERROR,
                        brokerUri = brokerUri,
                        baseTopic = baseTopic,
                        lastError = ex.localizedMessage ?: ex.javaClass.simpleName
                    )
                }
            }
        }
    }

    suspend fun testConnection(
        host: String,
        port: Int,
        username: String,
        password: String
    ): Result<String> = withContext(Dispatchers.IO) {
        val cleanHost = host.trim()
            .removePrefix("ssl://")
            .removePrefix("tcp://")
            .removePrefix("wss://")
            .removePrefix("ws://")
            .substringBefore("/")
        if (cleanHost.isBlank() || port !in 1..65535) {
            return@withContext Result.failure(IllegalArgumentException("Enter a valid host and port"))
        }
        if (username.isBlank() || password.isBlank()) {
            return@withContext Result.failure(IllegalArgumentException("Enter MQTT username and password"))
        }

        val uri = "ssl://$cleanHost:$port"
        var tempClient: MqttClient? = null
        try {
            tempClient = MqttClient(uri, "aura_test_${System.currentTimeMillis()}", MemoryPersistence())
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
            tempClient.disconnect(500L)
            Result.success("Connected successfully to $uri")
        } catch (ex: Exception) {
            Result.failure(ex)
        } finally {
            try {
                tempClient?.close()
            } catch (_: Exception) {
            }
        }
    }

    suspend fun disconnect() = mutex.withLock {
        disconnectInternal(MqttConnectionStatus.DISABLED, "")
    }

    private fun disconnectInternal(newStatus: MqttConnectionStatus, errorMessage: String) {
        val existing = client
        client = null
        activeConfigKey = null
        if (existing != null) {
            try {
                if (existing.isConnected) {
                    publishStatusInternal(
                        targetClient = existing,
                        baseTopic = currentBaseTopic,
                        online = false,
                        liveMode = false
                    )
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
                lastError = errorMessage,
                liveModeActive = false,
                liveEndsAtMs = 0L
            )
        }
    }

    fun publishTelemetryAsync(payloadJson: String) {
        scope.launch {
            publishJson("$currentBaseTopic/telemetry", payloadJson, qos = 1, retained = false)
        }
    }

    fun publishLiveAsync(payloadJson: String) {
        scope.launch {
            publishJson("$currentBaseTopic/live", payloadJson, qos = 0, retained = false)
        }
    }

    fun publishResponseAsync(payloadJson: String) {
        scope.launch {
            publishJson("$currentBaseTopic/response", payloadJson, qos = 1, retained = false)
        }
    }

    fun publishPresenceAsync(online: Boolean, liveMode: Boolean) {
        scope.launch {
            val activeClient = client ?: return@launch
            if (!activeClient.isConnected) return@launch
            publishStatusInternal(activeClient, currentBaseTopic, online, liveMode)
        }
    }

    private suspend fun publishJson(
        topic: String,
        payloadJson: String,
        qos: Int,
        retained: Boolean
    ) = withContext(Dispatchers.IO) {
        val activeClient = client ?: return@withContext
        if (!activeClient.isConnected) return@withContext
        try {
            val message = MqttMessage(payloadJson.toByteArray(StandardCharsets.UTF_8)).apply {
                this.qos = qos
                isRetained = retained
            }
            activeClient.publish(topic, message)
            _diagnosticsState.update {
                it.copy(
                    lastPublishMs = System.currentTimeMillis(),
                    lastPublishTopic = topic,
                    publishedCount = it.publishedCount + 1
                )
            }
        } catch (ex: MqttException) {
            _diagnosticsState.update {
                it.copy(lastError = ex.localizedMessage ?: "Publish failed")
            }
        } catch (_: Exception) {
        }
    }

    private fun subscribeToCommands(mqttClient: MqttClient, baseTopic: String) {
        try {
            mqttClient.subscribe("$baseTopic/cmd", 1)
        } catch (ex: Exception) {
            _diagnosticsState.update {
                it.copy(lastError = "Subscribe failed: ${ex.localizedMessage ?: ex.javaClass.simpleName}")
            }
        }
    }

    private fun publishStatusInternal(
        targetClient: MqttClient,
        baseTopic: String,
        online: Boolean,
        liveMode: Boolean
    ) {
        try {
            val payload = JSONObject().apply {
                put("online", online)
                put("live_mode", liveMode)
                put("timestamp_ms", System.currentTimeMillis())
            }.toString()
            val message = MqttMessage(payload.toByteArray(StandardCharsets.UTF_8)).apply {
                qos = 1
                isRetained = true
            }
            targetClient.publish("$baseTopic/status", message)
        } catch (_: Exception) {
        }
    }

    private fun handleIncomingCommand(rawPayload: String) {
        val parsed = runCatching { JSONObject(rawPayload) }.getOrNull() ?: return
        val action = parsed.optString("action", "").trim().uppercase()
        val requestId = parsed.optString("request_id", "").trim().takeIf { it.isNotEmpty() }

        val command = when (action) {
            "GET_TELEMETRY" -> MqttCommand.GetTelemetry(requestId)
            "START_LIVE" -> MqttCommand.StartLive(
                requestId = requestId,
                intervalSeconds = if (parsed.has("interval_sec")) {
                    parsed.optInt("interval_sec").coerceIn(2, 300)
                } else {
                    null
                },
                durationMinutes = if (parsed.has("duration_min")) {
                    parsed.optInt("duration_min").coerceIn(1, 120)
                } else {
                    null
                }
            )
            "STOP_LIVE" -> MqttCommand.StopLive(requestId)
            "PING" -> MqttCommand.Ping(requestId)
            else -> return
        }

        _diagnosticsState.update {
            it.copy(
                lastCommand = if (requestId != null) "$action ($requestId)" else action,
                lastCommandMs = System.currentTimeMillis()
            )
        }
        commandListener?.invoke(command)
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
}
