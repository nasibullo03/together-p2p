package dev.together.p2p.ui.screens

import android.app.DatePickerDialog
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.together.p2p.BuildConfig
import dev.together.p2p.location.RomanticStatsCalculator
import dev.together.p2p.map.GoogleMapsOption
import dev.together.p2p.map.MapProvider
import dev.together.p2p.storage.AppSettings
import dev.together.p2p.storage.StoredBridgeMode
import dev.together.p2p.ui.AppDestination
import dev.together.p2p.ui.AppUiState
import dev.together.p2p.ui.components.UpdateDownloadProgress
import dev.together.p2p.updater.GitHubReleaseInfo
import dev.together.p2p.updater.UpdateState
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    state: AppUiState,
    onBack: () -> Unit,
    onSelectMapProvider: (MapProvider) -> Unit,
    onUpdateSettings: ((AppSettings) -> AppSettings) -> Unit,
    onNavigate: (AppDestination) -> Unit,
    onCheckUpdates: () -> Unit,
    onDownloadUpdate: (GitHubReleaseInfo) -> Unit,
    onCancelDownload: () -> Unit = {},
    onInstallReadyUpdate: () -> Unit,
    onOpenInstallSettings: () -> Unit,
    onWipeHistory: () -> Unit,
    onWipeAllData: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    var showWipeConfirm by remember { mutableStateOf(false) }
    var showHistoryWipeConfirm by remember { mutableStateOf(false) }
    var customStyleDraft by remember(state.settings.customMapStyleUrl) {
        mutableStateOf(state.settings.customMapStyleUrl)
    }
    var customBridgesDraft by remember(state.settings.appSettings.customBridgeLines) {
        mutableStateOf(state.settings.appSettings.customBridgeLines)
    }

    LaunchedEffect(customStyleDraft) {
        if (customStyleDraft != state.settings.customMapStyleUrl) {
            kotlinx.coroutines.delay(700L)
            onUpdateSettings { it.copy(customMapStyleUrl = customStyleDraft) }
        }
    }
    LaunchedEffect(customBridgesDraft) {
        if (customBridgesDraft != state.settings.appSettings.customBridgeLines) {
            kotlinx.coroutines.delay(900L)
            onUpdateSettings { it.copy(customBridgeLines = customBridgesDraft) }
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
                ) {
                    Text("Очистить")
                }
            },
            dismissButton = {
                TextButton(onClick = { showHistoryWipeConfirm = false }) {
                    Text("Отмена")
                }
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
                ) {
                    Text("Удалить всё")
                }
            },
            dismissButton = {
                TextButton(onClick = { showWipeConfirm = false }) {
                    Text("Отмена")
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
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            SectionCard(title = "Выбор карты и загрузка тайлов") {
                val visibleProviders = remember {
                    MapProvider.entries.filter {
                        it != MapProvider.GOOGLE_MAPS || GoogleMapsOption.isAvailableInBuild()
                    }
                }
                visibleProviders.forEach { provider ->
                    val isSelected = state.settings.mapProvider == provider
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onSelectMapProvider(provider) }
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(
                            selected = isSelected,
                            onClick = { onSelectMapProvider(provider) },
                        )
                        Text(
                            text = provider.titleRu,
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }

                if (state.settings.mapProvider == MapProvider.MAPLIBRE_CUSTOM) {
                    OutlinedTextField(
                        value = customStyleDraft,
                        onValueChange = { url -> customStyleDraft = url },
                        label = { Text("URL JSON-стиля MapLibre или file://.../style.json") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                SwitchRow(
                    title = "Загружать тайлы карты через Tor",
                    subtitle = "Скрывает IP от OpenFreeMap; при 403/429 можно сменить выходной узел",
                    checked = state.settings.tilesOverTor,
                    onCheckedChange = { enabled ->
                        onUpdateSettings { it.copy(tilesOverTor = enabled) }
                    },
                )
            }

            SectionCard(title = "Сеть Tor и обход блокировок") {
                StoredBridgeMode.entries.forEach { mode ->
                    val label = when (mode) {
                        StoredBridgeMode.AUTO -> "Авто (сначала прямой, через 30 сек Snowflake / obfs4)"
                        StoredBridgeMode.DIRECT_ONLY -> "Только прямой Tor"
                        StoredBridgeMode.SNOWFLAKE -> "Мосты Snowflake (WebRTC)"
                        StoredBridgeMode.CUSTOM_OBFS4 -> "Свои мосты obfs4"
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onUpdateSettings { it.copy(bridgeMode = mode) } }
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(
                            selected = state.settings.appSettings.bridgeMode == mode,
                            onClick = { onUpdateSettings { it.copy(bridgeMode = mode) } },
                        )
                        Text(label, style = MaterialTheme.typography.bodyMedium)
                    }
                }

                if (state.settings.appSettings.bridgeMode == StoredBridgeMode.CUSTOM_OBFS4 ||
                    state.settings.appSettings.bridgeMode == StoredBridgeMode.AUTO
                ) {
                    OutlinedTextField(
                        value = customBridgesDraft,
                        onValueChange = { lines -> customBridgesDraft = lines },
                        label = { Text("Строки мостов obfs4 (по одной на строку)") },
                        minLines = 2,
                        maxLines = 5,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                SwitchRow(
                    title = "Ежедневная ротация .onion-адреса",
                    subtitle = "Обеспечивает дополнительную несвязываемость между днями",
                    checked = state.settings.appSettings.onionRotationEnabled,
                    onCheckedChange = { enabled ->
                        onUpdateSettings { it.copy(onionRotationEnabled = enabled) }
                    },
                )

                Text(
                    text = "Отпечаток текущего сеансового ключа Noise:",
                    style = MaterialTheme.typography.labelMedium,
                )
                Text(
                    text = state.sessionFingerprint ?: "Не создан (сеанс не активен)",
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                )
            }

            SectionCard(title = "Геолокация и автозапуск") {
                SwitchRow(
                    title = "Уведомления о «Наших местах»",
                    subtitle = "Локальное оповещение в шторку, когда партнёр приходит домой или в любимое место",
                    checked = state.settings.appSettings.placeArrivalNotificationsEnabled,
                    onCheckedChange = { enabled ->
                        onUpdateSettings { it.copy(placeArrivalNotificationsEnabled = enabled) }
                    },
                )
                SwitchRow(
                    title = "Показывать партнёру уровень батареи",
                    subtitle = "Передаётся в зашифрованном пакете геоданных",
                    checked = state.settings.appSettings.shareBatteryLevel,
                    onCheckedChange = { enabled ->
                        onUpdateSettings { it.copy(shareBatteryLevel = enabled) }
                    },
                )
                SwitchRow(
                    title = "Автозапуск после перезагрузки",
                    subtitle = "Восстанавливает службу гео и выход на связь Tor",
                    checked = state.settings.appSettings.autostartEnabled,
                    onCheckedChange = { enabled ->
                        onUpdateSettings { it.copy(autostartEnabled = enabled) }
                    },
                )
                OutlinedButton(
                    onClick = { onNavigate(AppDestination.PERMISSIONS) },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Мастер разрешений и автозапуска OEM")
                }
            }

            SectionCard(title = "История маршрутов (оффлайн + доотправка)") {
                SwitchRow(
                    title = "Записывать историю перемещений",
                    subtitle = "Сохраняет сглаженный маршрут локально даже без интернета",
                    checked = state.settings.appSettings.movementHistoryEnabled,
                    onCheckedChange = { enabled ->
                        onUpdateSettings { it.copy(movementHistoryEnabled = enabled) }
                    },
                )
                SwitchRow(
                    title = "Доотправлять пропущенный путь партнёру",
                    subtitle = "Передаёт накопленные за оффлайн точки сразу после возврата связи",
                    checked = state.settings.appSettings.historyShareWithPartner,
                    onCheckedChange = { enabled ->
                        onUpdateSettings { it.copy(historyShareWithPartner = enabled) }
                    },
                )
                Text("Срок хранения истории:", style = MaterialTheme.typography.labelMedium)
                listOf(24 to "24 часа", 168 to "7 дней", 720 to "30 дней").forEach { (hrs, lbl) ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onUpdateSettings { it.copy(historyRetentionHours = hrs) } }
                            .padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(
                            selected = state.settings.appSettings.historyRetentionHours == hrs,
                            onClick = { onUpdateSettings { it.copy(historyRetentionHours = hrs) } },
                        )
                        Text(lbl, style = MaterialTheme.typography.bodyMedium)
                    }
                }
                OutlinedButton(
                    onClick = { showHistoryWipeConfirm = true },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Очистить историю маршрутов сейчас")
                }
            }

            SectionCard(title = "Оформление") {
                listOf(
                    "SYSTEM" to "Как в системе",
                    "LIGHT" to "Нежная светлая",
                    "DARK" to "Бархатная тёмная",
                ).forEach { (mode, label) ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onUpdateSettings { it.copy(themeMode = mode) } }
                            .padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(
                            selected = state.settings.appSettings.themeMode == mode,
                            onClick = { onUpdateSettings { it.copy(themeMode = mode) } },
                        )
                        Text(label, style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }

            SectionCard(title = "Для двоих: профиль, дата и защита") {
                val epochDay = state.settings.appSettings.relationshipStartEpochDay
                val daysTogether = RomanticStatsCalculator.calculateRelationshipDays(epochDay)
                val dateFmt = remember { DateTimeFormatter.ofPattern("dd.MM.yyyy") }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(text = "Дата начала отношений", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            text = if (epochDay != null && daysTogether != null) {
                                "${LocalDate.ofEpochDay(epochDay).format(dateFmt)} • Вместе $daysTogether дн. 💞"
                            } else {
                                "Не указана (появится бейдж на карте и виджете)"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        TextButton(
                            onClick = {
                                val seed = epochDay?.let { LocalDate.ofEpochDay(it) } ?: LocalDate.now()
                                DatePickerDialog(
                                    context,
                                    { _, year, month, day ->
                                        val picked = LocalDate.of(year, month + 1, day).toEpochDay()
                                        onUpdateSettings { it.copy(relationshipStartEpochDay = picked) }
                                    },
                                    seed.year,
                                    seed.monthValue - 1,
                                    seed.dayOfMonth,
                                ).apply {
                                    datePicker.maxDate = System.currentTimeMillis()
                                }.show()
                            },
                        ) {
                            Text(if (epochDay != null) "Изменить" else "Указать")
                        }
                        if (epochDay != null) {
                            TextButton(
                                onClick = { onUpdateSettings { it.copy(relationshipStartEpochDay = null) } },
                            ) {
                                Text("Сброс")
                            }
                        }
                    }
                }
                OutlinedButton(
                    onClick = { onNavigate(AppDestination.PROFILE) },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Изменить имя и фото")
                }
                OutlinedButton(
                    onClick = { onNavigate(AppDestination.PAIRING) },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Экран сопряжения / QR-код")
                }
                SwitchRow(
                    title = "Блокировка входа (биометрия / PIN)",
                    subtitle = "Запрашивать системную проверку при открытии приложения",
                    checked = state.settings.appSettings.appLockEnabled,
                    onCheckedChange = { enabled ->
                        onUpdateSettings { it.copy(appLockEnabled = enabled) }
                    },
                )
            }

            if (BuildConfig.ENABLE_SELF_UPDATE) {
                SectionCard(title = "Автообновление (GitHub Releases)") {
                    Text(
                        text = "Установлена версия: ${BuildConfig.VERSION_NAME}",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    SwitchRow(
                        title = "Автопроверка обновлений при запуске",
                        subtitle = "Проверяет релизы в github.com/${BuildConfig.GITHUB_REPO} и проверяет подпись APK",
                        checked = state.settings.appSettings.autoCheckUpdates,
                        onCheckedChange = { enabled ->
                            onUpdateSettings { it.copy(autoCheckUpdates = enabled) }
                        },
                    )
                    OutlinedButton(
                        onClick = onCheckUpdates,
                        enabled = state.updateState !is UpdateState.Checking &&
                            state.updateState !is UpdateState.Downloading,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            if (state.updateState is UpdateState.Checking) "Проверка релизов…"
                            else "Проверить обновления сейчас"
                        )
                    }
                    when (val up = state.updateState) {
                        is UpdateState.UpToDate -> Text(
                            text = "Установлена актуальная версия (${up.currentVersion})",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        is UpdateState.Available -> Button(
                            onClick = { onDownloadUpdate(up.release) },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            val sizeSuffix = up.release.apkSizeBytes.takeIf { it > 0L }?.let {
                                String.format(Locale.US, " (%.1f МБ)", it / (1024.0 * 1024.0))
                            }.orEmpty()
                            Text("Скачать и установить ${up.release.tagName}$sizeSuffix")
                        }
                        is UpdateState.Downloading -> Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            UpdateDownloadProgress(state = up)
                            OutlinedButton(
                                onClick = onCancelDownload,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text("Отменить загрузку")
                            }
                        }
                        is UpdateState.ReadyToInstall -> Button(
                            onClick = onInstallReadyUpdate,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("Установить ${up.release.tagName} (подпись проверена)")
                        }
                        is UpdateState.NeedsInstallPermission -> Button(
                            onClick = onOpenInstallSettings,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("Разрешить установку обновлений")
                        }
                        is UpdateState.Error -> Text(
                            text = up.message,
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall,
                        )
                        else -> Unit
                    }
                }
            } else {
                Text(
                    text = "Together P2P · версия ${BuildConfig.VERSION_NAME}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            OutlinedButton(
                onClick = { showWipeConfirm = true },
                colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp),
            ) {
                Text("Сбросить пару и стереть все ключи")
            }

            Spacer(modifier = Modifier.height(16.dp))
        }
    }
}

@Composable
private fun SectionCard(
    title: String,
    content: @Composable () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
            )
            content()
        }
    }
}

@Composable
private fun SwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onCheckedChange(!checked) }
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(end = 12.dp),
        ) {
            Text(text = title, style = MaterialTheme.typography.bodyMedium)
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
