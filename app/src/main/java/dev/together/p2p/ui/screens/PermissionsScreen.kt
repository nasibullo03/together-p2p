package dev.together.p2p.ui.screens

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.together.p2p.permissions.OemAutostartNavigator
import dev.together.p2p.permissions.PermissionStatus

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PermissionsScreen(
    permissions: PermissionStatus,
    onRequestLocationPermission: (() -> Unit) -> Boolean,
    onRequireDisclosure: () -> Unit,
    onRefreshPermissions: () -> Unit,
    onOpenOemAutostart: () -> Unit,
    onContinue: () -> Unit,
    modifier: Modifier = Modifier,
    oemAutostartReviewed: Boolean = false,
) {
    val context = LocalContext.current
    val oemGuide = remember { OemAutostartNavigator.buildAutostartGuide() }
    val totalRequired = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) 4 else 3
    val grantedCount = listOfNotNull(
        permissions.fineLocation,
        permissions.backgroundLocation,
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) permissions.notifications else null,
        permissions.batteryOptimizationIgnored || oemAutostartReviewed,
    ).count { it }

    val locationLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        onRefreshPermissions()
    }

    val singlePermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) {
        onRefreshPermissions()
    }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        topBar = {
            TopAppBar(title = { Text("Доступы и работа в фоне") })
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
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Шаг 3 из 4 · Разрешения",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                )
                Surface(
                    shape = androidx.compose.foundation.shape.RoundedCornerShape(10.dp),
                    color = if (grantedCount >= totalRequired) {
                        MaterialTheme.colorScheme.secondaryContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceVariant
                    },
                ) {
                    Text(
                        text = "Готово: $grantedCount из $totalRequired",
                        style = MaterialTheme.typography.labelMedium,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                    )
                }
            }
            Text(
                text = "Чтобы карта работала стабильно даже при свернутом приложении, выдайте необходимые разрешения по шагам.",
                style = MaterialTheme.typography.bodyMedium,
            )

            PermissionItemCard(
                title = "1. Точная геолокация",
                description = "Необходима для определения вашей позиции и расчёта расстояния до партнёра.",
                granted = permissions.fineLocation,
                buttonText = "Выдать доступ к геолокации",
                onActionClick = {
                    val allowed = onRequestLocationPermission {
                        locationLauncher.launch(
                            arrayOf(
                                Manifest.permission.ACCESS_FINE_LOCATION,
                                Manifest.permission.ACCESS_COARSE_LOCATION,
                            )
                        )
                    }
                    if (!allowed) onRequireDisclosure()
                },
            )

            PermissionItemCard(
                title = "2. Геолокация в фоне («Всегда»)",
                description = "Откройте Разрешения → Местоположение → выберите «Разрешить в любом режиме».",
                granted = permissions.backgroundLocation,
                buttonText = "Открыть настройки приложения",
                onActionClick = {
                    val allowed = onRequestLocationPermission {
                        runCatching {
                            context.startActivity(OemAutostartNavigator.appDetailsIntent(context.packageName))
                        }
                    }
                    if (!allowed) onRequireDisclosure()
                },
            )

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                PermissionItemCard(
                    title = "3. Уведомления",
                    description = "Требуется Android 13+ для постоянного индикатора защищённой фоновой службы и запросов «ПИНГ».",
                    granted = permissions.notifications,
                    buttonText = "Разрешить уведомления",
                    onActionClick = {
                        singlePermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    },
                )
            }

            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "4. Питание и автозапуск (${oemGuide.manufacturerLabel})",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f),
                        )
                        StatusChip(granted = permissions.batteryOptimizationIgnored || oemAutostartReviewed)
                    }
                    if (oemAutostartReviewed && !permissions.batteryOptimizationIgnored) {
                        Text(
                            text = "Настройки автозапуска открывались — при желании отключите экономию батареи.",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                    Text(
                        text = oemGuide.stepsText,
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(
                            onClick = {
                                runCatching {
                                    context.startActivity(OemAutostartNavigator.batterySettingsIntent())
                                }
                            },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("Батарея")
                        }
                        OutlinedButton(
                            onClick = onOpenOemAutostart,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("Мастер автозапуска")
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            Button(
                onClick = {
                    onRefreshPermissions()
                    onContinue()
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp),
            ) {
                Text("Продолжить")
            }
        }
    }
}

@Composable
private fun PermissionItemCard(
    title: String,
    description: String,
    granted: Boolean,
    buttonText: String,
    onActionClick: () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                StatusChip(granted = granted)
            }
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
            )
            if (!granted) {
                OutlinedButton(
                    onClick = onActionClick,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(buttonText)
                }
            }
        }
    }
}

@Composable
private fun StatusChip(granted: Boolean) {
    Surface(
        shape = MaterialTheme.shapes.small,
        color = if (granted) {
            MaterialTheme.colorScheme.secondaryContainer
        } else {
            MaterialTheme.colorScheme.errorContainer
        },
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Icon(
                imageVector = if (granted) Icons.Outlined.CheckCircle else Icons.Outlined.WarningAmber,
                contentDescription = null,
                tint = if (granted) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.error,
            )
            Text(
                text = if (granted) "Выдано" else "Нужно",
                style = MaterialTheme.typography.labelMedium,
            )
        }
    }
}
