package com.aura.family.ui.settings

import android.app.TimePickerDialog
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.AccessTime
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material.icons.rounded.Sensors
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.size
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aura.family.data.preferences.AuraPreferencesRepository
import com.aura.family.ui.theme.AlertCrimson
import com.aura.family.ui.theme.DeepNavy
import com.aura.family.ui.theme.SoftTeal
import com.aura.family.ui.theme.SuccessEmerald
import kotlinx.coroutines.flow.collectLatest
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppSettingsScreen(
    viewModel: AppSettingsViewModel,
    onNavigateBack: () -> Unit
) {
    val context = LocalContext.current
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    var showMqttPassword by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        viewModel.savedEvents.collectLatest { message ->
            snackbarHostState.showSnackbar(message)
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
        topBar = {
            TopAppBar(
                title = { Text("App Settings") },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = "Back"
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface
                )
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp)
        ) {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                shape = RoundedCornerShape(16.dp)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    OutlinedTextField(
                        value = uiState.baseUrl,
                        onValueChange = viewModel::updateBaseUrl,
                        label = { Text("Main Website / Domain URL") },
                        placeholder = { Text(AuraPreferencesRepository.DEFAULT_BASE_URL) },
                        leadingIcon = { Icon(Icons.Rounded.Public, contentDescription = null) },
                        isError = uiState.urlError != null,
                        supportingText = {
                            Text(uiState.urlError ?: "Base domain used for Home & Telemetry endpoints.")
                        },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Uri,
                            imeAction = ImeAction.Next
                        ),
                        modifier = Modifier.fillMaxWidth()
                    )

                    OutlinedTextField(
                        value = uiState.homeEndpoint,
                        onValueChange = viewModel::updateHomeEndpoint,
                        label = { Text("Home Endpoint Path") },
                        placeholder = { Text("/home") },
                        leadingIcon = { Icon(Icons.Rounded.Home, contentDescription = null) },
                        supportingText = {
                            Text("Appended to Main URL (e.g. /home loads maindomain/home).")
                        },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Uri,
                            imeAction = ImeAction.Next
                        ),
                        modifier = Modifier.fillMaxWidth()
                    )

                    OutlinedTextField(
                        value = uiState.userName,
                        onValueChange = viewModel::updateUserName,
                        label = { Text("User Name") },
                        placeholder = { Text("Sanjay") },
                        leadingIcon = { Icon(Icons.Rounded.Person, contentDescription = null) },
                        isError = uiState.nameError != null,
                        supportingText = if (uiState.nameError != null) {
                            { Text(uiState.nameError.orEmpty()) }
                        } else {
                            null
                        },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(
                            capitalization = KeyboardCapitalization.Words,
                            imeAction = ImeAction.Done
                        ),
                        modifier = Modifier.fillMaxWidth()
                    )

                    HorizontalDivider(modifier = Modifier.padding(vertical = 2.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                            Text(
                                text = "Show Bottom Bar",
                                style = MaterialTheme.typography.titleSmall
                            )
                            Text(
                                text = "Toggle the Home / SOS / Back bar on the main screen.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = uiState.showBottomBar,
                            onCheckedChange = viewModel::updateShowBottomBar
                        )
                    }
                }
            }

            // Daily Reminder Notifications (2 daily scheduled notifications + custom message)
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                shape = RoundedCornerShape(16.dp)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.NotificationsActive,
                                contentDescription = null,
                                tint = SoftTeal
                            )
                            Column {
                                Text(
                                    text = "Daily Check-In Reminders",
                                    style = MaterialTheme.typography.titleMedium
                                )
                                Text(
                                    text = "2 daily notifications with custom message",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        Switch(
                            checked = uiState.dailyReminderEnabled,
                            onCheckedChange = viewModel::updateDailyReminderEnabled
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        OutlinedButton(
                            onClick = {
                                TimePickerDialog(
                                    context,
                                    { _, selectedHour, selectedMinute ->
                                        viewModel.updateDailyReminderTime(1, selectedHour, selectedMinute)
                                    },
                                    uiState.dailyReminder1Hour,
                                    uiState.dailyReminder1Minute,
                                    false
                                ).show()
                            },
                            enabled = uiState.dailyReminderEnabled,
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(Icons.Rounded.AccessTime, contentDescription = null)
                            Spacer(modifier = Modifier.width(6.dp))
                            Column {
                                Text(
                                    text = "Reminder 1",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Text(
                                    text = formatTime12Hour(
                                        uiState.dailyReminder1Hour,
                                        uiState.dailyReminder1Minute
                                    ),
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }

                        OutlinedButton(
                            onClick = {
                                TimePickerDialog(
                                    context,
                                    { _, selectedHour, selectedMinute ->
                                        viewModel.updateDailyReminderTime(2, selectedHour, selectedMinute)
                                    },
                                    uiState.dailyReminder2Hour,
                                    uiState.dailyReminder2Minute,
                                    false
                                ).show()
                            },
                            enabled = uiState.dailyReminderEnabled,
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(Icons.Rounded.AccessTime, contentDescription = null)
                            Spacer(modifier = Modifier.width(6.dp))
                            Column {
                                Text(
                                    text = "Reminder 2",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Text(
                                    text = formatTime12Hour(
                                        uiState.dailyReminder2Hour,
                                        uiState.dailyReminder2Minute
                                    ),
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }
                    }

                    OutlinedTextField(
                        value = uiState.dailyReminderMessage,
                        onValueChange = viewModel::updateDailyReminderMessage,
                        enabled = uiState.dailyReminderEnabled,
                        label = { Text("Notification Message") },
                        placeholder = { Text(AuraPreferencesRepository.DEFAULT_DAILY_REMINDER_MESSAGE) },
                        supportingText = {
                            Text("Default: ${AuraPreferencesRepository.DEFAULT_DAILY_REMINDER_MESSAGE}")
                        },
                        maxLines = 2,
                        keyboardOptions = KeyboardOptions(
                            capitalization = KeyboardCapitalization.Sentences,
                            imeAction = ImeAction.Done
                        ),
                        modifier = Modifier.fillMaxWidth()
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        TextButton(
                            onClick = viewModel::resetDailyReminderMessageDefault,
                            enabled = uiState.dailyReminderEnabled
                        ) {
                            Text("Reset default")
                        }
                        TextButton(
                            onClick = viewModel::sendTestDailyReminder,
                            enabled = uiState.dailyReminderEnabled
                        ) {
                            Text("Test notification")
                        }
                    }
                }
            }

            // EMQX Serverless MQTT & Live Mode
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                shape = RoundedCornerShape(16.dp)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Sensors,
                                contentDescription = null,
                                tint = SoftTeal
                            )
                            Column {
                                Text(
                                    text = "EMQX MQTT Trigger Tag (HTTPS Data)",
                                    style = MaterialTheme.typography.titleMedium
                                )
                                Text(
                                    text = "Persistent TLS 8883 · keepAlive 60s · telemetry HTTPS-only",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        Switch(
                            checked = uiState.mqttEnabled,
                            onCheckedChange = viewModel::updateMqttEnabled
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        OutlinedTextField(
                            value = uiState.mqttHost,
                            onValueChange = viewModel::updateMqttHost,
                            label = { Text("Broker Host") },
                            placeholder = { Text(AuraPreferencesRepository.DEFAULT_MQTT_HOST) },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(
                                keyboardType = KeyboardType.Uri,
                                imeAction = ImeAction.Next
                            ),
                            modifier = Modifier.weight(0.7f)
                        )
                        OutlinedTextField(
                            value = uiState.mqttPortText,
                            onValueChange = viewModel::updateMqttPortText,
                            label = { Text("TLS Port") },
                            placeholder = { Text("8883") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(
                                keyboardType = KeyboardType.Number,
                                imeAction = ImeAction.Next
                            ),
                            modifier = Modifier.weight(0.3f)
                        )
                    }

                    OutlinedTextField(
                        value = uiState.mqttUsername,
                        onValueChange = viewModel::updateMqttUsername,
                        label = { Text("MQTT Username") },
                        placeholder = { Text("Enter EMQX device username") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(
                            imeAction = ImeAction.Next
                        ),
                        modifier = Modifier.fillMaxWidth()
                    )

                    OutlinedTextField(
                        value = uiState.mqttPassword,
                        onValueChange = viewModel::updateMqttPassword,
                        label = { Text("MQTT Password") },
                        placeholder = { Text("Stored on-device only") },
                        singleLine = true,
                        visualTransformation = if (showMqttPassword) {
                            VisualTransformation.None
                        } else {
                            PasswordVisualTransformation()
                        },
                        trailingIcon = {
                            IconButton(onClick = { showMqttPassword = !showMqttPassword }) {
                                Icon(
                                    imageVector = if (showMqttPassword) {
                                        Icons.Rounded.VisibilityOff
                                    } else {
                                        Icons.Rounded.Visibility
                                    },
                                    contentDescription = if (showMqttPassword) "Hide password" else "Show password"
                                )
                            }
                        },
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Password,
                            imeAction = ImeAction.Next
                        ),
                        modifier = Modifier.fillMaxWidth()
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        OutlinedTextField(
                            value = uiState.mqttTriggerTopic,
                            onValueChange = viewModel::updateMqttTriggerTopic,
                            label = { Text("Telemetry Topic") },
                            placeholder = { Text(AuraPreferencesRepository.DEFAULT_MQTT_TRIGGER_TOPIC) },
                            supportingText = {
                                Text("HTTPS trigger tag")
                            },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(
                                imeAction = ImeAction.Next
                            ),
                            modifier = Modifier.weight(0.68f)
                        )
                        OutlinedTextField(
                            value = uiState.mqttCheckIntervalSecText,
                            onValueChange = viewModel::updateMqttCheckIntervalSecText,
                            label = { Text("Check (s)") },
                            placeholder = { Text("30") },
                            supportingText = {
                                Text("5–300 s")
                            },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(
                                keyboardType = KeyboardType.Number,
                                imeAction = ImeAction.Next
                            ),
                            modifier = Modifier.weight(0.32f)
                        )
                    }

                    OutlinedTextField(
                        value = uiState.mqttNotificationTopic,
                        onValueChange = viewModel::updateMqttNotificationTopic,
                        label = { Text("Notification Topic") },
                        placeholder = { Text(AuraPreferencesRepository.DEFAULT_MQTT_NOTIFICATION_TOPIC) },
                        supportingText = {
                            Text("Displays local app alert when target_user matches, then clears tag")
                        },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(
                            imeAction = ImeAction.Done
                        ),
                        modifier = Modifier.fillMaxWidth()
                    )

                    Text(
                        text = "Telemetry: ${uiState.effectiveTriggerTopicPreview} (QoS 1 · Retained)\n" +
                            "Notification: ${uiState.effectiveNotificationTopicPreview} (QoS 1 · Retained)\n" +
                            "No GPS/battery data ever sent over MQTT",
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontFamily = FontFamily.Monospace
                        ),
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    OutlinedButton(
                        onClick = viewModel::testMqttConnectionAndReadTags,
                        enabled = !uiState.isTestingMqtt && uiState.mqttHost.isNotBlank() &&
                            uiState.mqttUsername.isNotBlank() && uiState.mqttPassword.isNotBlank(),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        if (uiState.isTestingMqtt) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("Connecting & Reading Tags...")
                        } else {
                            Text("Test Connection & Read Tags")
                        }
                    }

                    if (!uiState.mqttTestMessage.isNullOrBlank()) {
                        Text(
                            text = uiState.mqttTestMessage.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                            color = if (uiState.mqttTestSuccess) SuccessEmerald else AlertCrimson,
                            fontWeight = FontWeight.Medium
                        )
                    }

                    if (uiState.mqttTagPreview.isNotBlank()) {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                text = "Current ${uiState.effectiveTriggerTopicPreview} Data",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            androidx.compose.material3.Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = DeepNavy,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    text = uiState.mqttTagPreview,
                                    style = MaterialTheme.typography.labelSmall.copy(
                                        fontFamily = FontFamily.Monospace
                                    ),
                                    color = Color(0xFFE2E8F0),
                                    modifier = Modifier.padding(10.dp)
                                )
                            }
                        }
                    }

                    if (uiState.mqttNotificationTagPreview.isNotBlank()) {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                text = "Current ${uiState.effectiveNotificationTopicPreview} Data",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            androidx.compose.material3.Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = DeepNavy,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    text = uiState.mqttNotificationTagPreview,
                                    style = MaterialTheme.typography.labelSmall.copy(
                                        fontFamily = FontFamily.Monospace
                                    ),
                                    color = Color(0xFFE2E8F0),
                                    modifier = Modifier.padding(10.dp)
                                )
                            }
                        }
                    }
                }
            }

            Card(
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceVariant
                ),
                shape = RoundedCornerShape(14.dp)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "Home WebView URL",
                        style = MaterialTheme.typography.labelLarge
                    )
                    Text(
                        text = uiState.homeUrlPreview,
                        style = MaterialTheme.typography.bodyMedium.copy(
                            fontFamily = FontFamily.Monospace
                        ),
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))

                    Text(
                        text = "Telemetry API Endpoint",
                        style = MaterialTheme.typography.labelLarge
                    )
                    Text(
                        text = uiState.telemetryEndpointPreview,
                        style = MaterialTheme.typography.bodyMedium.copy(
                            fontFamily = FontFamily.Monospace
                        ),
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Spacer(modifier = Modifier.height(4.dp))

            Button(
                onClick = viewModel::saveSettings,
                enabled = !uiState.isSaving,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp),
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = DeepNavy,
                    contentColor = Color.White
                )
            ) {
                Text(
                    text = if (uiState.isSaving) "Saving..." else "Save Settings",
                    style = MaterialTheme.typography.labelLarge
                )
            }
        }
    }
}

private fun formatTime12Hour(hour24: Int, minute: Int): String {
    val amPm = if (hour24 < 12) "AM" else "PM"
    val hour12 = when (val mod = hour24 % 12) {
        0 -> 12
        else -> mod
    }
    return String.format(Locale.US, "%d:%02d %s", hour12, minute, amPm)
}
