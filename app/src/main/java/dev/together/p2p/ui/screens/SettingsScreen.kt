package dev.together.p2p.ui.screens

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
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.together.p2p.map.GoogleMapsOption
import dev.together.p2p.map.MapProvider
import dev.together.p2p.storage.AppSettings
import dev.together.p2p.storage.StoredBridgeMode
import dev.together.p2p.ui.AppDestination
import dev.together.p2p.ui.AppUiState

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    state: AppUiState,
    onBack: () -> Unit,
    onSelectMapProvider: (MapProvider) -> Unit,
    onUpdateSettings: ((AppSettings) -> AppSettings) -> Unit,
    onNavigate: (AppDestination) -> Unit,
    onWipeAllData: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var showWipeConfirm by remember { mutableStateOf(false) }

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
                MapProvider.entries.forEach { provider ->
                    val isSelected = state.settings.mapProvider == provider
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onSelectMapProvider(provider) }
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(
                            checked = isSelected,
                            onCheckedChange = { onSelectMapProvider(provider) },
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = provider.titleRu,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            if (provider == MapProvider.GOOGLE_MAPS && !GoogleMapsOption.isAvailableInBuild()) {
                                Text(
                                    text = "Приватная сборка без Google Play Services: отображается MapLibre",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }

                if (state.settings.mapProvider == MapProvider.MAPLIBRE_CUSTOM) {
                    OutlinedTextField(
                        value = state.settings.customMapStyleUrl,
                        onValueChange = { url ->
                            onUpdateSettings { it.copy(customMapStyleUrl = url) }
                        },
                        label = { Text("URL стиля MapLibre или file://.../style.json") },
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
                        StoredBridgeMode.AUTO -> "Авто (сначала прямой, через 12 сек Snowflake / obfs4)"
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
                        value = state.settings.appSettings.customBridgeLines,
                        onValueChange = { lines ->
                            onUpdateSettings { it.copy(customBridgeLines = lines) }
                        },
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

            SectionCard(title = "Профиль, пара и защита входа") {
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
