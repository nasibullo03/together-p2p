package dev.together.p2p.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.together.p2p.BuildConfig
import dev.together.p2p.diagnostics.DiagnosticExportPreview
import dev.together.p2p.diagnostics.DiagnosticUiSnapshot
import dev.together.p2p.ui.theme.AmberConnecting
import dev.together.p2p.ui.theme.EmeraldOnline
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun DiagnosticExportConfirmDialog(
    preview: DiagnosticExportPreview,
    isSaveMode: Boolean,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(if (isSaveMode) "Сохранить отчёт (ZIP)" else "Поделиться отчётом (ZIP)")
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "В архив включаются только обезличенные логи работы и сбоев (ключи, .onion-адреса, мосты и точные координаты автоматически вырезаются и перепроверяются):",
                    style = MaterialTheme.typography.bodySmall,
                )
                val fileList = if (preview.files.isEmpty()) {
                    "• system_state.log (снимок состояния)"
                } else {
                    preview.files.joinToString("\n") { "• ${it.fileName} (${it.sizeBytes} Б)" }
                }
                Text(
                    text = fileList,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                )
                Text(
                    text = "Отчёт никуда не отправляется автоматически.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (!preview.privacyCheckPassed) {
                    Text(
                        text = "Проверка приватности обнаружила потенциально чувствительные фрагменты — экспорт заблокирован до очистки логов.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                enabled = preview.privacyCheckPassed,
            ) {
                Text(if (isSaveMode) "Выбрать папку" else "Поделиться")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Отмена") }
        },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DiagnosticScreen(
    snapshot: DiagnosticUiSnapshot,
    onBack: () -> Unit,
    onToggleLogging: (Boolean) -> Unit,
    onPrepareExportPreview: ((DiagnosticExportPreview) -> Unit) -> Unit,
    onConfirmExportZip: ((String) -> Unit) -> Unit,
    onClearLogs: () -> Unit,
    modifier: Modifier = Modifier,
    onSaveZipToUri: (Uri, (String) -> Unit) -> Unit = { _, cb -> cb("Сохранение недоступно") },
) {
    val context = LocalContext.current
    var pendingPreview by remember { mutableStateOf<DiagnosticExportPreview?>(null) }
    var pendingActionMode by remember { mutableStateOf("SHARE") }
    var statusNotice by remember { mutableStateOf<String?>(null) }
    val fmt = remember { SimpleDateFormat("dd.MM HH:mm:ss", Locale.getDefault()) }

    val saveDocumentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/zip"),
    ) { uri ->
        if (uri != null) {
            statusNotice = "Сохранение ZIP-архива…"
            onSaveZipToUri(uri) { msg -> statusNotice = msg }
        }
    }

    pendingPreview?.let { preview ->
        DiagnosticExportConfirmDialog(
            preview = preview,
            isSaveMode = pendingActionMode == "SAVE",
            onConfirm = {
                pendingPreview = null
                if (pendingActionMode == "SAVE") {
                    saveDocumentLauncher.launch("together-diagnostics-${System.currentTimeMillis()}.zip")
                } else {
                    statusNotice = "Подготовка архива…"
                    onConfirmExportZip { msg -> statusNotice = msg }
                }
            },
            onDismiss = { pendingPreview = null },
        )
    }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        topBar = {
            TopAppBar(
                title = { Text("Режим диагностики") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "Назад")
                    }
                },
            )
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(16.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = "Безопасная локальная запись событий и сбоев (crash.log) без ключей, .onion-адресов и GPS-координат.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            statusNotice?.let { msg ->
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = msg,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(12.dp),
                    )
                }
            }

            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("Состояние подсистем", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    DiagRow("Версия приложения", "${BuildConfig.VERSION_NAME}", EmeraldOnline)
                    DiagRow("Встроенный Tor", BuildConfig.TOR_ANDROID_VERSION, EmeraldOnline)
                    DiagRow("Сессия процесса", snapshot.sessionId, MaterialTheme.colorScheme.primary)
                    DiagRow("Приложение", localizeState(snapshot.appState), statusColor(snapshot.appState))
                    DiagRow("Tor", localizeState(snapshot.torState), statusColor(snapshot.torState))
                    DiagRow("Onion Service", snapshot.onionServiceState, statusColor(snapshot.onionServiceState))
                    DiagRow("P2P канал", localizeState(snapshot.p2pState), statusColor(snapshot.p2pState))
                    DiagRow("Криптосессия Noise", localizeState(snapshot.cryptoSessionState), statusColor(snapshot.cryptoSessionState))
                    DiagRow("База SQLCipher", localizeState(snapshot.databaseState), statusColor(snapshot.databaseState))
                    DiagRow("Keystore Vault", localizeState(snapshot.keystoreVaultState), statusColor(snapshot.keystoreVaultState))
                    DiagRow("Геолокация", localizeState(snapshot.locationState), statusColor(snapshot.locationState))
                    DiagRow(
                        "Последнее соединение",
                        snapshot.lastSuccessfulConnectUtcMs?.let { fmt.format(Date(it)) } ?: "—",
                        MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    DiagRow(
                        "Последний гео-фикс",
                        snapshot.lastLocationUpdateUtcMs?.let { fmt.format(Date(it)) } ?: "—",
                        MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    DiagRow("Переподключений P2P", snapshot.reconnectCount.toString(), MaterialTheme.colorScheme.onSurfaceVariant)
                    DiagRow("Размер логов", "${snapshot.totalLogBytes / 1024} КБ", MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }

            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                            Text("Записывать логи событий и сбоев", style = MaterialTheme.typography.bodyMedium)
                            Text(
                                text = "Хранение локально (до 7 дней с автоочисткой)",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(checked = snapshot.loggingEnabled, onCheckedChange = onToggleLogging)
                    }

                    Button(
                        onClick = {
                            pendingActionMode = "SHARE"
                            onPrepareExportPreview { preview -> pendingPreview = preview }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(Icons.Outlined.Share, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Поделиться отчётом (WhatsApp / TG)")
                    }

                    OutlinedButton(
                        onClick = {
                            pendingActionMode = "SAVE"
                            onPrepareExportPreview { preview -> pendingPreview = preview }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(Icons.Outlined.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Сохранить отчёт (ZIP) на телефон")
                    }

                    OutlinedButton(
                        onClick = {
                            val summary = buildString {
                                appendLine("Together P2P v${BuildConfig.VERSION_NAME} | Tor ${BuildConfig.TOR_ANDROID_VERSION}")
                                appendLine("Session=${snapshot.sessionId} Tor=${snapshot.torState} P2P=${snapshot.p2pState}")
                                appendLine("Crypto=${snapshot.cryptoSessionState} DB=${snapshot.databaseState} Keystore=${snapshot.keystoreVaultState}")
                                appendLine("Location=${snapshot.locationState} Reconnects=${snapshot.reconnectCount} Errors=${snapshot.recentErrors.size}")
                                snapshot.recentErrors.take(5).forEach { e ->
                                    appendLine("- ${e.component.name} [${e.errorCode ?: "ERR"}]: ${e.safeMessage}")
                                }
                            }
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            cm?.setPrimaryClip(ClipData.newPlainText("Together Diagnostics Summary", summary))
                            statusNotice = "Краткая обезличенная сводка скопирована."
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(Icons.Outlined.ContentCopy, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Скопировать краткую сводку")
                    }

                    OutlinedButton(
                        onClick = {
                            onClearLogs()
                            statusNotice = "Локальные диагностические логи очищены."
                        },
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Очистить диагностические логи")
                    }
                }
            }

            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = "Последние ошибки и сбои (${snapshot.recentErrors.size})",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                    )
                    if (snapshot.recentErrors.isEmpty()) {
                        Text(
                            text = "Сбоев и ошибок не зафиксировано.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        var expandedIndex by remember { mutableStateOf<Int?>(null) }
                        snapshot.recentErrors.take(20).forEachIndexed { idx, err ->
                            val codePart = err.errorCode?.let { " [$it]" }.orEmpty()
                            val hasFullTrace = err.safeMessage.length > 140
                            val isExpanded = expandedIndex == idx
                            val shownText = if (!hasFullTrace || isExpanded) {
                                err.safeMessage
                            } else {
                                "${err.safeMessage.take(140)}…"
                            }
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.7f),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        expandedIndex = if (isExpanded) null else idx
                                    },
                            ) {
                                Column(
                                    modifier = Modifier.padding(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Text(
                                        text = "${fmt.format(Date(err.timestampUtcMs))} · ${err.component.name}$codePart: $shownText",
                                        style = MaterialTheme.typography.bodySmall,
                                        fontFamily = FontFamily.Monospace,
                                    )
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.End,
                                    ) {
                                        if (hasFullTrace) {
                                            TextButton(
                                                onClick = { expandedIndex = if (isExpanded) null else idx },
                                            ) {
                                                Text(if (isExpanded) "Свернуть" else "Полный стек")
                                            }
                                        }
                                        TextButton(
                                            onClick = {
                                                val full = "${fmt.format(Date(err.timestampUtcMs))} | ${err.component.name}$codePart | ${err.safeMessage}"
                                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                                cm?.setPrimaryClip(ClipData.newPlainText("Crash Trace", full))
                                                statusNotice = "Запись ошибки скопирована."
                                            },
                                        ) {
                                            Text("Копировать")
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(12.dp))
        }
    }
}

@Composable
private fun DiagRow(label: String, value: String, dotColor: Color) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(0.45f),
        )
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.weight(0.55f),
        ) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(dotColor),
            )
            Text(
                text = value,
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
            )
        }
    }
}

@Composable
private fun statusColor(raw: String): Color = when {
    raw.contains("ERROR") || raw.contains("FAIL") || raw.contains("CRASH") -> MaterialTheme.colorScheme.error
    raw.contains("CONNECTED") || raw.contains("ACTIVE") || raw.contains("OK") || raw.contains("OPEN") || raw.contains("TRACKING") -> EmeraldOnline
    raw.contains("BOOT") || raw.contains("CONNECT") || raw.contains("INIT") -> AmberConnecting
    else -> MaterialTheme.colorScheme.onSurfaceVariant
}

private fun localizeState(raw: String): String = when (raw) {
    "INITIALIZED" -> "Запущено"
    "FOREGROUND" -> "Активно"
    "BACKGROUND" -> "В фоне"
    "CONNECTED_DIRECT" -> "Подключён (прямой)"
    "CONNECTED_SNOWFLAKE" -> "Подключён (Snowflake)"
    "CONNECTED_OBFS4" -> "Подключён (obfs4)"
    "BOOTSTRAPPING" -> "Подключение…"
    "SLEEPING" -> "Пауза"
    "STOPPED" -> "Остановлен"
    "CONNECTED" -> "Подключено"
    "DISCONNECTED" -> "Отключено"
    "NOISE_ACTIVE" -> "Noise активен"
    "IDLE" -> "Ожидание"
    "SQLCIPHER_OPEN" -> "Открыта (SQLCipher)"
    "SQLCIPHER_LOAD_ERROR" -> "Ошибка SQLCipher"
    "KEYSTORE_OK" -> "В порядке"
    "KEYSTORE_NEW" -> "Создано"
    "KEYSTORE_ERROR" -> "Ошибка Keystore"
    "TRACKING" -> "Отслеживается"
    "BALANCED_BACKGROUND" -> "Обычный режим"
    "LIVE" -> "Лайв режим"
    "PAUSED" -> "Невидимка"
    else -> raw
}
