package dev.together.p2p.ui.screens

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.BugReport
import androidx.compose.material.icons.outlined.CalendarMonth
import androidx.compose.material.icons.outlined.CloudDownload
import androidx.compose.material.icons.outlined.DeleteForever
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.FavoriteBorder
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Map
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.Palette
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.Policy
import androidx.compose.material.icons.outlined.QrCode2
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.SystemUpdate
import androidx.compose.material.icons.outlined.Widgets
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SelectableDates
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.together.p2p.BuildConfig
import dev.together.p2p.diagnostics.DiagnosticExportPreview
import dev.together.p2p.location.RomanticStatsCalculator
import dev.together.p2p.map.GoogleMapsOption
import dev.together.p2p.map.MapProvider
import dev.together.p2p.storage.AppSettings
import dev.together.p2p.storage.StoredBridgeMode
import dev.together.p2p.ui.AppDestination
import dev.together.p2p.ui.AppUiState
import dev.together.p2p.ui.theme.EmeraldOnline
import dev.together.p2p.updater.GitHubReleaseInfo
import dev.together.p2p.updater.UpdateState
import dev.together.p2p.widget.TogetherWidgetProvider
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    state: AppUiState,
    onBack: () -> Unit,
    onSelectMapProvider: (MapProvider) -> Unit,
    onUpdateSettings: ((AppSettings) -> AppSettings) -> Unit,
    onNavigate: (AppDestination) -> Unit,
    onCheckUpdates: () -> Unit,
    onDownloadUpdate: (GitHubReleaseInfo) -> Unit,
    onCancelDownload: () -> Unit,
    onInstallReadyUpdate: () -> Unit,
    onOpenInstallSettings: () -> Unit,
    onWipeHistory: () -> Unit,
    onWipeAllData: () -> Unit,
    modifier: Modifier = Modifier,
    onRotateTorExit: () -> Unit = {},
    onPrefetchOfflineMap: () -> Unit = {},
    onCancelOfflinePrefetch: () -> Unit = {},
    onPrepareDiagnosticPreview: ((DiagnosticExportPreview) -> Unit) -> Unit = {},
    onShareDiagnosticLogs: ((String) -> Unit) -> Unit = {},
    onSaveDiagnosticLogs: (Uri, (String) -> Unit) -> Unit = { _, cb -> cb("Сохранение недоступно") },
    onConsumeHistoryRetentionFocus: () -> Unit = {},
) {
    val context = LocalContext.current
    var showWipeConfirm by remember { mutableStateOf(false) }
    var showHistoryWipeConfirm by remember { mutableStateOf(false) }
    var showPrivacyDialog by remember { mutableStateOf(false) }
    var activePicker by remember { mutableStateOf<SettingsPicker?>(null) }
    var pendingDiagPreview by remember { mutableStateOf<DiagnosticExportPreview?>(null) }
    var pendingDiagActionMode by remember { mutableStateOf("SHARE") }
    var diagShareNotice by remember { mutableStateOf<String?>(null) }
    var showInvalidDraftDiscardDialog by remember { mutableStateOf(false) }
    var showRelationshipDatePicker by rememberSaveable { mutableStateOf(false) }

    val saveDiagZipLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/zip"),
    ) { uri ->
        if (uri != null) {
            diagShareNotice = "Сохранение ZIP-архива…"
            onSaveDiagnosticLogs(uri) { msg -> diagShareNotice = msg }
        }
    }

    LaunchedEffect(state.openHistoryRetentionPicker) {
        if (state.openHistoryRetentionPicker) {
            activePicker = SettingsPicker.HISTORY_RETENTION
            onConsumeHistoryRetentionFocus()
        }
    }

    var customStyleDraft by remember(state.settings.customMapStyleUrl) {
        mutableStateOf(state.settings.customMapStyleUrl)
    }
    var customBridgesDraft by remember(state.settings.appSettings.customBridgeLines) {
        mutableStateOf(state.settings.appSettings.customBridgeLines)
    }
    var draftSavedBanner by remember { mutableStateOf<String?>(null) }

    val invalidBridgeLine = remember(customBridgesDraft) {
        customBridgesDraft.lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .firstOrNull { !it.startsWith("obfs4 ") && !it.startsWith("snowflake ") && !it.startsWith("webtunnel ") }
    }
    val invalidStyleUrl = remember(customStyleDraft) {
        val trimmed = customStyleDraft.trim()
        trimmed.isNotEmpty() && !trimmed.startsWith("https://") && !trimmed.startsWith("file://")
    }

    // UX-04: Track live values via rememberUpdatedState so fast Back never checks stale composition state.
    val latestSettings by rememberUpdatedState(state.settings)
    val latestStyleDraft by rememberUpdatedState(customStyleDraft)
    val latestBridgesDraft by rememberUpdatedState(customBridgesDraft)
    val latestInvalidStyle by rememberUpdatedState(invalidStyleUrl)
    val latestInvalidBridge by rememberUpdatedState(invalidBridgeLine)
    val latestOnUpdateSettings by rememberUpdatedState(onUpdateSettings)

    DisposableEffect(Unit) {
        onDispose {
            val curStyle = latestStyleDraft.trim()
            val styleDirty = curStyle != latestSettings.customMapStyleUrl && !latestInvalidStyle
            val curBridges = latestBridgesDraft.trim()
            val bridgesDirty = curBridges != latestSettings.appSettings.customBridgeLines && latestInvalidBridge == null
            if (styleDirty || bridgesDirty) {
                latestOnUpdateSettings { s ->
                    s.copy(
                        customMapStyleUrl = if (styleDirty) curStyle else s.customMapStyleUrl,
                        customBridgeLines = if (bridgesDirty) curBridges else s.customBridgeLines,
                    )
                }
            }
        }
    }

    pendingDiagPreview?.let { preview ->
        DiagnosticExportConfirmDialog(
            preview = preview,
            isSaveMode = pendingDiagActionMode == "SAVE",
            onConfirm = {
                pendingDiagPreview = null
                if (pendingDiagActionMode == "SAVE") {
                    saveDiagZipLauncher.launch("together-diagnostics-${System.currentTimeMillis()}.zip")
                } else {
                    diagShareNotice = "Подготовка архива…"
                    onShareDiagnosticLogs { msg -> diagShareNotice = msg }
                }
            },
            onDismiss = { pendingDiagPreview = null },
        )
    }

    activePicker?.let { picker ->
        when (picker) {
            SettingsPicker.MAP_PROVIDER -> {
                val visibleProviders = MapProvider.entries.filter {
                    it != MapProvider.GOOGLE_MAPS || GoogleMapsOption.isAvailableInBuild()
                }
                SingleChoicePickerDialog(
                    title = "Провайдер карты",
                    items = visibleProviders.map { it to it.titleRu },
                    selected = state.settings.mapProvider,
                    onSelect = {
                        onSelectMapProvider(it)
                        activePicker = null
                    },
                    onDismiss = { activePicker = null },
                )
            }
            SettingsPicker.BRIDGE_MODE -> {
                SingleChoicePickerDialog(
                    title = "Режим сети Tor",
                    items = listOf(
                        StoredBridgeMode.AUTO to "Авто (прямой, затем Snowflake / obfs4)",
                        StoredBridgeMode.DIRECT_ONLY to "Только прямой Tor",
                        StoredBridgeMode.SNOWFLAKE to "Мосты Snowflake (WebRTC)",
                        StoredBridgeMode.CUSTOM_OBFS4 to "Свои мосты obfs4",
                    ),
                    selected = state.settings.appSettings.bridgeMode,
                    onSelect = {
                        onUpdateSettings { s -> s.copy(bridgeMode = it) }
                        activePicker = null
                    },
                    onDismiss = { activePicker = null },
                )
            }
            SettingsPicker.HISTORY_RETENTION -> {
                SingleChoicePickerDialog(
                    title = "Срок хранения истории",
                    items = listOf(24 to "24 часа", 168 to "7 дней", 720 to "30 дней"),
                    selected = state.settings.appSettings.historyRetentionHours,
                    onSelect = {
                        onUpdateSettings { s -> s.copy(historyRetentionHours = it) }
                        activePicker = null
                    },
                    onDismiss = { activePicker = null },
                )
            }
            SettingsPicker.THEME_MODE -> {
                SingleChoicePickerDialog(
                    title = "Оформление",
                    items = listOf(
                        "SYSTEM" to "Как в системе",
                        "LIGHT" to "Нежная светлая",
                        "DARK" to "Бархатная тёмная",
                    ),
                    selected = state.settings.appSettings.themeMode,
                    onSelect = {
                        onUpdateSettings { s -> s.copy(themeMode = it) }
                        activePicker = null
                    },
                    onDismiss = { activePicker = null },
                )
            }
        }
    }

    if (showHistoryWipeConfirm) {
        AlertDialog(
            onDismissRequest = { showHistoryWipeConfirm = false },
            title = { Text("Очистить историю маршрутов?") },
            text = { Text("Все локально сохранённые маршруты будут удалены без возможности восстановления.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        showHistoryWipeConfirm = false
                        onWipeHistory()
                    },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                ) { Text("Очистить") }
            },
            dismissButton = {
                TextButton(onClick = { showHistoryWipeConfirm = false }) { Text("Отмена") }
            },
        )
    }

    if (showPrivacyDialog) {
        AlertDialog(
            onDismissRequest = { showPrivacyDialog = false },
            title = { Text("Политика конфиденциальности") },
            text = {
                Column(
                    modifier = Modifier
                        .heightIn(max = 380.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        "Together P2P работает без серверов, аккаунтов, аналитики и рекламы. Координаты, история маршрутов, " +
                            "заметки «Настроение» и список «Наших мест» шифруются локально (SQLCipher AES-256 + ключ Android Keystore AES-256-GCM) " +
                            "и передаются напрямую партнёру по Tor Onion Service v3 (Noise E2EE). Аватары (с удалённым EXIF) хранятся в приватной папке приложения.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Text(
                        "• Никакой фоновой телеметрии: нет облачных бэкапов и автовыгрузки координат; ZIP-логи диагностики (без координат, .onion и ключей) выгружаются только по вашей кнопке.\n" +
                            "• Геолокация: передаётся только партнёру; в любой момент можно включить «Невидимку».\n" +
                            "• Камера и фото: используются только при сканировании QR и выборе фото; EXIF-метаданные удаляются.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { showPrivacyDialog = false }) { Text("Закрыть") }
            },
        )
    }

    if (showWipeConfirm) {
        AlertDialog(
            onDismissRequest = { showWipeConfirm = false },
            title = { Text("Стереть все данные?") },
            text = {
                Text("Будут безвозвратно удалены ключи шифрования, привязка к партнёру, фото профиля и локальная база координат.")
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showWipeConfirm = false
                        onWipeAllData()
                    },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                ) { Text("Удалить всё") }
            },
            dismissButton = {
                TextButton(onClick = { showWipeConfirm = false }) { Text("Отмена") }
            },
        )
    }

    val hasInvalidDraft = invalidStyleUrl || invalidBridgeLine != null
    BackHandler(enabled = hasInvalidDraft) {
        showInvalidDraftDiscardDialog = true
    }

    if (showInvalidDraftDiscardDialog) {
        AlertDialog(
            onDismissRequest = { showInvalidDraftDiscardDialog = false },
            title = { Text("Неверный формат параметров") },
            text = {
                Text("Строки мостов Tor или URL стиля карты содержат ошибку и не могут быть сохранены. Исправить или отменить несохранённый ввод и выйти?")
            },
            confirmButton = {
                TextButton(onClick = { showInvalidDraftDiscardDialog = false }) {
                    Text("Исправить")
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        showInvalidDraftDiscardDialog = false
                        customStyleDraft = state.settings.customMapStyleUrl
                        customBridgesDraft = state.settings.appSettings.customBridgeLines
                        onBack()
                    },
                ) {
                    Text("Отменить и выйти")
                }
            },
        )
    }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        topBar = {
            TopAppBar(
                title = { Text("Настройки") },
                navigationIcon = {
                    IconButton(
                        onClick = {
                            if (hasInvalidDraft) {
                                showInvalidDraftDiscardDialog = true
                            } else {
                                onBack()
                            }
                        },
                    ) {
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
                .padding(horizontal = 16.dp, vertical = 8.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            SettingsStatusSummaryCard(state = state)

            // 1. Map & Tor Network
            SectionCard(title = "Карта и сеть Tor", icon = Icons.Outlined.Shield) {
                PickerRow(
                    icon = Icons.Outlined.Map,
                    title = "Стиль карты",
                    value = state.settings.mapProvider.titleRu,
                    onClick = { activePicker = SettingsPicker.MAP_PROVIDER },
                )
                if (state.settings.mapProvider == MapProvider.MAPLIBRE_CUSTOM) {
                    OutlinedTextField(
                        value = customStyleDraft,
                        onValueChange = { customStyleDraft = it },
                        label = { Text("URL стиля MapLibre (https:// или file://)") },
                        isError = invalidStyleUrl,
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (invalidStyleUrl) {
                        Text(
                            "URL должен начинаться с https:// или file://",
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                }
                HorizontalDivider()
                SwitchRow(
                    title = "Тайлы карты через Tor",
                    subtitle = "Скрывает ваш IP от сервера карт",
                    checked = state.settings.tilesOverTor,
                    onCheckedChange = { enabled -> onUpdateSettings { it.copy(tilesOverTor = enabled) } },
                )
                HorizontalDivider()
                PickerRow(
                    icon = Icons.Outlined.Security,
                    title = "Режим Tor и мосты",
                    value = when (state.settings.appSettings.bridgeMode) {
                        StoredBridgeMode.AUTO -> "Авто"
                        StoredBridgeMode.DIRECT_ONLY -> "Прямой"
                        StoredBridgeMode.SNOWFLAKE -> "Snowflake"
                        StoredBridgeMode.CUSTOM_OBFS4 -> "Свои obfs4"
                    },
                    onClick = { activePicker = SettingsPicker.BRIDGE_MODE },
                )
                if (state.settings.appSettings.bridgeMode == StoredBridgeMode.CUSTOM_OBFS4 ||
                    state.settings.appSettings.bridgeMode == StoredBridgeMode.AUTO
                ) {
                    OutlinedTextField(
                        value = customBridgesDraft,
                        onValueChange = {
                            customBridgesDraft = it
                            draftSavedBanner = null
                        },
                        label = { Text("Строки мостов (obfs4 / snowflake / webtunnel)") },
                        isError = invalidBridgeLine != null,
                        minLines = 2,
                        maxLines = 5,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (invalidBridgeLine != null) {
                        Text(
                            "Неверный формат строки: ожидается obfs4 / snowflake / webtunnel",
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                }
                if (customStyleDraft.trim() != state.settings.customMapStyleUrl ||
                    customBridgesDraft.trim() != state.settings.appSettings.customBridgeLines
                ) {
                    Button(
                        onClick = {
                            onUpdateSettings {
                                it.copy(
                                    customMapStyleUrl = if (!invalidStyleUrl) customStyleDraft.trim() else it.customMapStyleUrl,
                                    customBridgeLines = if (invalidBridgeLine == null) customBridgesDraft.trim() else it.customBridgeLines,
                                )
                            }
                            draftSavedBanner = "Параметры карты и мостов сохранены"
                        },
                        enabled = !invalidStyleUrl && invalidBridgeLine == null,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Сохранить и применить")
                    }
                }
                draftSavedBanner?.let {
                    Text(it, color = EmeraldOnline, style = MaterialTheme.typography.labelSmall)
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(
                        onClick = onRotateTorExit,
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(Icons.Outlined.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.size(4.dp))
                        Text("Сменить узел Tor", maxLines = 1, fontSize = 12.sp)
                    }
                    OutlinedButton(
                        onClick = {
                            if (state.offlineCacheProgress != null) onCancelOfflinePrefetch() else onPrefetchOfflineMap()
                        },
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(Icons.Outlined.CloudDownload, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.size(4.dp))
                        Text(if (state.offlineCacheProgress != null) "Отмена" else "Кэш города", maxLines = 1, fontSize = 12.sp)
                    }
                }
                state.offlineCacheProgress?.let { p ->
                    LinearProgressIndicator(progress = { p }, modifier = Modifier.fillMaxWidth())
                }
                state.offlineCacheStatus?.let { statusText ->
                    Text(
                        text = statusText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                HorizontalDivider()
                SwitchRow(
                    title = "Ежедневная ротация .onion-адреса",
                    subtitle = "Суточная смена адреса без публикации постоянного сервиса",
                    checked = state.settings.appSettings.onionRotationEnabled,
                    onCheckedChange = { enabled -> onUpdateSettings { it.copy(onionRotationEnabled = enabled) } },
                )
                Text(
                    text = "Встроенный Tor: ${BuildConfig.TOR_ANDROID_VERSION}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (BuildConfig.ENABLE_SELF_UPDATE) {
                    OutlinedButton(
                        onClick = onCheckUpdates,
                        enabled = state.updateState !is UpdateState.Checking && state.updateState !is UpdateState.Downloading,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(Icons.Outlined.SystemUpdate, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.size(6.dp))
                        Text(
                            if (state.updateState is UpdateState.Checking) "Проверка новых выпусков…"
                            else "Проверить выпуск (Tor и приложение)",
                            maxLines = 1,
                            fontSize = 12.sp,
                        )
                    }
                    UpdateStatusDetailsBlock(
                        updateState = state.updateState,
                        onDownloadUpdate = onDownloadUpdate,
                        onCancelDownload = onCancelDownload,
                        onInstallReadyUpdate = onInstallReadyUpdate,
                        onOpenInstallSettings = onOpenInstallSettings,
                    )
                } else {
                    Text(
                        text = "Встроенный Tor обновляется в составе новых версий приложения (динамическая подгрузка бинарников отключена для защиты ключей).",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(
                    text = "Отпечаток Noise: ${state.sessionFingerprint ?: "не активен"}",
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            // 2. For Two (Profile, Relationship Date, QR, Widget, Theme)
            SectionCard(title = "Для двоих", icon = Icons.Outlined.FavoriteBorder) {
                val epochDay = state.settings.appSettings.relationshipStartEpochDay
                val daysTogether = RomanticStatsCalculator.calculateRelationshipDays(epochDay)
                val dateFmt = remember { DateTimeFormatter.ofPattern("dd.MM.yyyy") }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(Icons.Outlined.CalendarMonth, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                        Column {
                            Text("Дата начала отношений", style = MaterialTheme.typography.bodyMedium)
                            Text(
                                text = if (epochDay != null && daysTogether != null) {
                                    "${LocalDate.ofEpochDay(epochDay).format(dateFmt)} • $daysTogether дн."
                                } else "Не указана",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    Row {
                        TextButton(
                            onClick = { showRelationshipDatePicker = true },
                        ) { Text(if (epochDay != null) "Изменить" else "Указать") }
                        if (epochDay != null) {
                            TextButton(onClick = { onUpdateSettings { it.copy(relationshipStartEpochDay = null) } }) {
                                Text("Сброс")
                            }
                        }
                    }
                }
                if (showRelationshipDatePicker) {
                    val seedDate = epochDay?.let { LocalDate.ofEpochDay(it) } ?: LocalDate.now()
                    val seedUtcMs = seedDate.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
                    val maxUtcMs = LocalDate.now().plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli() - 1L
                    val datePickerState = rememberDatePickerState(
                        initialSelectedDateMillis = seedUtcMs,
                        selectableDates = object : SelectableDates {
                            override fun isSelectableDate(utcTimeMillis: Long): Boolean = utcTimeMillis <= maxUtcMs
                        },
                    )
                    DatePickerDialog(
                        onDismissRequest = { showRelationshipDatePicker = false },
                        confirmButton = {
                            TextButton(
                                onClick = {
                                    datePickerState.selectedDateMillis?.let { millis ->
                                        val pickedEpochDay = Instant.ofEpochMilli(millis)
                                            .atZone(ZoneOffset.UTC)
                                            .toLocalDate()
                                            .toEpochDay()
                                        onUpdateSettings { it.copy(relationshipStartEpochDay = pickedEpochDay) }
                                    }
                                    showRelationshipDatePicker = false
                                },
                            ) { Text("Выбрать") }
                        },
                        dismissButton = {
                            TextButton(onClick = { showRelationshipDatePicker = false }) { Text("Отмена") }
                        },
                    ) {
                        DatePicker(state = datePickerState)
                    }
                }
                HorizontalDivider()
                ActionNavRow(Icons.Outlined.Person, "Имя и фото профиля", null) { onNavigate(AppDestination.PROFILE) }
                ActionNavRow(Icons.Outlined.QrCode2, "Сопряжение и QR-код", null) { onNavigate(AppDestination.PAIRING) }
                PickerRow(
                    icon = Icons.Outlined.Palette,
                    title = "Тема оформления",
                    value = when (state.settings.appSettings.themeMode) {
                        "LIGHT" -> "Светлая"
                        "DARK" -> "Тёмная"
                        else -> "Системная"
                    },
                    onClick = { activePicker = SettingsPicker.THEME_MODE },
                )
                val appWidgetMgr = remember(context) { AppWidgetManager.getInstance(context) }
                if (appWidgetMgr.isRequestPinAppWidgetSupported) {
                    ActionNavRow(Icons.Outlined.Widgets, "Добавить виджет на экран", null) {
                        runCatching {
                            appWidgetMgr.requestPinAppWidget(
                                ComponentName(context, TogetherWidgetProvider::class.java),
                                null,
                                null,
                            )
                        }
                    }
                }
            }

            // 3. Notifications & Privacy
            SectionCard(title = "Уведомления и приватность", icon = Icons.Outlined.Notifications) {
                SwitchRow(
                    title = "Звук знаков внимания",
                    subtitle = "Сигнал и вибрация для «Скучаю ❤️» и других импульсов",
                    checked = state.settings.appSettings.pulseSoundEnabled,
                    onCheckedChange = { enabled -> onUpdateSettings { it.copy(pulseSoundEnabled = enabled) } },
                )
                SwitchRow(
                    title = "Не отвлекать, пока карта открыта",
                    subtitle = "Показывать знаки только баннером внутри приложения",
                    checked = state.settings.appSettings.suppressAlertsInForeground,
                    onCheckedChange = { enabled -> onUpdateSettings { it.copy(suppressAlertsInForeground = enabled) } },
                )
                SwitchRow(
                    title = "Тихие часы",
                    subtitle = "Без звука с ${state.settings.appSettings.quietHoursStartHour}:00 до ${state.settings.appSettings.quietHoursEndHour}:00",
                    checked = state.settings.appSettings.quietHoursEnabled,
                    onCheckedChange = { enabled -> onUpdateSettings { it.copy(quietHoursEnabled = enabled) } },
                )
                if (state.settings.appSettings.quietHoursEnabled) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(
                            Triple(23, 8, "23:00–08:00"),
                            Triple(22, 7, "22:00–07:00"),
                            Triple(0, 9, "00:00–09:00"),
                        ).forEach { (startH, endH, label) ->
                            FilterChip(
                                selected = state.settings.appSettings.quietHoursStartHour == startH &&
                                    state.settings.appSettings.quietHoursEndHour == endH,
                                onClick = {
                                    onUpdateSettings { it.copy(quietHoursStartHour = startH, quietHoursEndHour = endH) }
                                },
                                label = { Text(label) },
                            )
                        }
                    }
                }
                HorizontalDivider()
                SwitchRow(
                    title = "Прибытие в «Наши места»",
                    subtitle = "Локальное оповещение при входе в отмеченную зону",
                    checked = state.settings.appSettings.placeArrivalNotificationsEnabled,
                    onCheckedChange = { enabled -> onUpdateSettings { it.copy(placeArrivalNotificationsEnabled = enabled) } },
                )
                SwitchRow(
                    title = "Уход из «Наших мест»",
                    subtitle = "Локальное оповещение, когда партнёр покидает зону",
                    checked = state.settings.appSettings.placeDepartureNotificationsEnabled,
                    onCheckedChange = { enabled -> onUpdateSettings { it.copy(placeDepartureNotificationsEnabled = enabled) } },
                )
                SwitchRow(
                    title = "Низкий заряд партнёра (< 15%)",
                    subtitle = "Тихое предупреждение, если телефон партнёра разряжается",
                    checked = state.settings.appSettings.lowBatteryAlertEnabled,
                    onCheckedChange = { enabled -> onUpdateSettings { it.copy(lowBatteryAlertEnabled = enabled) } },
                )
                SwitchRow(
                    title = "Показывать партнёру свой заряд",
                    subtitle = "Передаётся в зашифрованном пакете геоданных",
                    checked = state.settings.appSettings.shareBatteryLevel,
                    onCheckedChange = { enabled -> onUpdateSettings { it.copy(shareBatteryLevel = enabled) } },
                )
                HorizontalDivider()
                SwitchRow(
                    title = "Блокировка входа (биометрия / PIN)",
                    subtitle = "Системная проверка при открытии приложения",
                    checked = state.settings.appSettings.appLockEnabled,
                    onCheckedChange = { enabled -> onUpdateSettings { it.copy(appLockEnabled = enabled) } },
                )
                SwitchRow(
                    title = "Защита экрана от скриншотов",
                    subtitle = "Блокирует снимки экрана и превью в списке задач (FLAG_SECURE)",
                    checked = state.settings.appSettings.screenCaptureProtected,
                    onCheckedChange = { enabled -> onUpdateSettings { it.copy(screenCaptureProtected = enabled) } },
                )
                SwitchRow(
                    title = "Автозапуск после перезагрузки",
                    subtitle = "Восстанавливает службу гео и связь Tor",
                    checked = state.settings.appSettings.autostartEnabled,
                    onCheckedChange = { enabled -> onUpdateSettings { it.copy(autostartEnabled = enabled) } },
                )
                ActionNavRow(Icons.Outlined.Lock, "Мастер разрешений и OEM", null) { onNavigate(AppDestination.PERMISSIONS) }
            }

            // 4. History & System
            SectionCard(title = "История и система", icon = Icons.Outlined.History) {
                SwitchRow(
                    title = "Записывать историю маршрутов",
                    subtitle = "Локальное хранение в SQLCipher (даже оффлайн)",
                    checked = state.settings.appSettings.movementHistoryEnabled,
                    onCheckedChange = { enabled -> onUpdateSettings { it.copy(movementHistoryEnabled = enabled) } },
                )
                SwitchRow(
                    title = "Доотправлять пропущенный путь",
                    subtitle = "Передаёт накопленные точки после возврата связи",
                    checked = state.settings.appSettings.historyShareWithPartner,
                    onCheckedChange = { enabled -> onUpdateSettings { it.copy(historyShareWithPartner = enabled) } },
                )
                PickerRow(
                    icon = Icons.Outlined.History,
                    title = "Срок хранения истории",
                    value = when (state.settings.appSettings.historyRetentionHours) {
                        24 -> "24 часа"
                        720 -> "30 дней"
                        else -> "7 дней"
                    },
                    onClick = { activePicker = SettingsPicker.HISTORY_RETENTION },
                )
                ActionNavRow(Icons.Outlined.BugReport, "Режим диагностики", null) { onNavigate(AppDestination.DIAGNOSTIC) }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(
                        onClick = {
                            pendingDiagActionMode = "SHARE"
                            onPrepareDiagnosticPreview { preview -> pendingDiagPreview = preview }
                        },
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(Icons.Outlined.Share, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.size(4.dp))
                        Text("Поделиться логами", maxLines = 1, fontSize = 12.sp)
                    }
                    OutlinedButton(
                        onClick = {
                            pendingDiagActionMode = "SAVE"
                            onPrepareDiagnosticPreview { preview -> pendingDiagPreview = preview }
                        },
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(Icons.Outlined.Download, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.size(4.dp))
                        Text("Скачать ZIP", maxLines = 1, fontSize = 12.sp)
                    }
                }
                diagShareNotice?.let {
                    Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                }
                ActionNavRow(Icons.Outlined.Policy, "Политика конфиденциальности", null) { showPrivacyDialog = true }
            }

            // 5. GitHub Self-Updater preferences (github flavor only; check button lives in Section 1)
            if (BuildConfig.ENABLE_SELF_UPDATE) {
                SectionCard(title = "Обновления (GitHub Releases)", icon = Icons.Outlined.SystemUpdate) {
                    Text("Версия приложения: ${BuildConfig.VERSION_NAME} · Tor ${BuildConfig.TOR_ANDROID_VERSION}", style = MaterialTheme.typography.bodySmall)
                    SwitchRow(
                        title = "Автопроверка при запуске",
                        subtitle = "Проверяет github.com/${BuildConfig.GITHUB_REPO} и подпись APK",
                        checked = state.settings.appSettings.autoCheckUpdates,
                        onCheckedChange = { enabled -> onUpdateSettings { it.copy(autoCheckUpdates = enabled) } },
                    )
                    SwitchRow(
                        title = "Обновления через Tor",
                        subtitle = "Скрывает IP при проверке и загрузке APK",
                        checked = state.settings.appSettings.updatesOverTor,
                        onCheckedChange = { enabled -> onUpdateSettings { it.copy(updatesOverTor = enabled) } },
                    )
                }
            }

            // 6. Visually separated Danger Zone
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(20.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.45f)),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(Icons.Outlined.DeleteForever, contentDescription = null, tint = MaterialTheme.colorScheme.error)
                        Text(
                            "Опасная зона",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    OutlinedButton(
                        onClick = { showHistoryWipeConfirm = true },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Очистить историю маршрутов")
                    }
                    Button(
                        onClick = { showWipeConfirm = true },
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Сбросить пару и стереть все ключи")
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))
        }
    }
}
