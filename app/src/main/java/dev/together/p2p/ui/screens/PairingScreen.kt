package dev.together.p2p.ui.screens

import android.Manifest
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Build
import android.os.PersistableBundle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.QrCodeScanner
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
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import dev.together.p2p.ui.AppUiState
import dev.together.p2p.ui.PairingStep
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PairingScreen(
    state: AppUiState,
    canNavigateBack: Boolean,
    onBack: () -> Unit,
    onMarkSelfCodeShared: () -> Unit,
    onImportPartnerCode: (String) -> Unit,
    onFinalizeMutualExchange: () -> Unit,
    onConfirmSasMatch: () -> Unit,
    onResetPairing: () -> Unit,
    modifier: Modifier = Modifier,
    onScheduleClipboardClear: (String) -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var partnerUriInput by remember { mutableStateOf("") }
    var showScanner by remember { mutableStateOf(false) }
    var copiedFeedback by remember { mutableStateOf(false) }
    var clipboardCountdownSec by remember { mutableIntStateOf(0) }
    var showShareConfirm by remember { mutableStateOf(false) }
    var cameraDeniedHint by remember { mutableStateOf(false) }
    var confirmResetPair by remember { mutableStateOf(false) }

    val cameraPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            cameraDeniedHint = false
            showScanner = true
        } else {
            cameraDeniedHint = true
        }
    }

    if (showShareConfirm) {
        AlertDialog(
            onDismissRequest = { showShareConfirm = false },
            title = { Text("Поделиться кодом пары?") },
            text = {
                Text("Ссылка tg2p://pair даёт право запросить сопряжение с вашим устройством. Пересылайте её только лично партнёру.")
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showShareConfirm = false
                        val sendIntent = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_TEXT, state.selfPairUri)
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        runCatching {
                            context.startActivity(Intent.createChooser(sendIntent, "Отправить код пары").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        }
                        onMarkSelfCodeShared()
                    },
                ) {
                    Text("Отправить")
                }
            },
            dismissButton = {
                TextButton(onClick = { showShareConfirm = false }) { Text("Отмена") }
            },
        )
    }

    if (confirmResetPair) {
        AlertDialog(
            onDismissRequest = { confirmResetPair = false },
            title = { Text("Разорвать текущую пару?") },
            text = { Text("Текущие ключи связи и история координат этого партнёра будут удалены, чтобы создать новую пару.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmResetPair = false
                        onResetPairing()
                    },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                ) {
                    Text("Разорвать")
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmResetPair = false }) {
                    Text("Отмена")
                }
            },
        )
    }

    if (showScanner) {
        QrScannerOverlay(
            onQrScanned = { raw ->
                showScanner = false
                partnerUriInput = raw
                onImportPartnerCode(raw)
            },
            onClose = { showScanner = false },
        )
        return
    }

    val qrBitmap by produceState<Bitmap?>(initialValue = null, state.selfPairUri) {
        value = withContext(Dispatchers.IO) {
            QrUtils.generateQrBitmap(state.selfPairUri, sizePx = 512)
        }
    }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        topBar = {
            TopAppBar(
                title = { Text("Связь двоих устройств") },
                navigationIcon = {
                    if (canNavigateBack) {
                        IconButton(onClick = onBack) {
                            Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "Назад")
                        }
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
            when (state.pairingStep) {
                PairingStep.PAIRED -> PairedSummarySection(
                    partnerName = state.partnerState?.displayName ?: "Партнёр",
                    emojis = state.sasEmojis,
                    digits = state.sasDigits.orEmpty(),
                    onRequestReset = { confirmResetPair = true },
                )
                PairingStep.SAS_VERIFY -> SasVerificationSection(
                    emojis = state.sasEmojis,
                    digits = state.sasDigits.orEmpty(),
                    onConfirmSasMatch = onConfirmSasMatch,
                    onResetPairing = onResetPairing,
                )
                PairingStep.MUTUAL_EXCHANGE -> {
                Text(
                    text = "Для защиты Tor v3 от любого постороннего трафика необходимо обменяться ключами в обе стороны (А ↔ Б).",
                    style = MaterialTheme.typography.bodyMedium,
                )

                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Text(
                            text = "Шаг 1. Передайте свой код партнёру",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        val qr = qrBitmap
                        if (qr != null) {
                            Image(
                                bitmap = qr.asImageBitmap(),
                                contentDescription = "Ваш QR-код пары",
                                modifier = Modifier.size(200.dp),
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            OutlinedButton(
                                onClick = {
                                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                    val clip = ClipData.newPlainText("Together Pair Code", state.selfPairUri).apply {
                                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                            description.extras = PersistableBundle().apply {
                                                putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                                            }
                                        }
                                    }
                                    cm?.setPrimaryClip(clip)
                                    copiedFeedback = true
                                    clipboardCountdownSec = 60
                                    onMarkSelfCodeShared()
                                    val expectedCopied = state.selfPairUri
                                    onScheduleClipboardClear(expectedCopied)
                                    scope.launch {
                                        for (rem in 59 downTo 0) {
                                            delay(1_000L)
                                            clipboardCountdownSec = rem
                                        }
                                        copiedFeedback = false
                                        clipboardCountdownSec = 0
                                    }
                                },
                                modifier = Modifier.weight(1f),
                            ) {
                                Icon(Icons.Outlined.ContentCopy, contentDescription = null, modifier = Modifier.size(18.dp))
                                Text(if (copiedFeedback) " Скопировано" else " Копировать")
                            }
                            OutlinedButton(
                                onClick = { showShareConfirm = true },
                                modifier = Modifier.weight(1f),
                            ) {
                                Icon(Icons.Outlined.Share, contentDescription = null, modifier = Modifier.size(18.dp))
                                Text(" Поделиться")
                            }
                        }
                        if (clipboardCountdownSec > 0) {
                            Text(
                                text = "Буфер обмена очистится автоматически через $clipboardCountdownSec с",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        OutlinedButton(
                            onClick = onMarkSelfCodeShared,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("Партнёр уже отсканировал мой QR")
                        }
                        if (state.selfCodeShared) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.CheckCircle,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.secondary,
                                    modifier = Modifier.size(18.dp),
                                )
                                Text("Ваш код отмечен как переданный", style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }

                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            text = "Шаг 2. Добавьте код партнёра",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                        OutlinedButton(
                            onClick = {
                                val granted = ContextCompat.checkSelfPermission(
                                    context,
                                    Manifest.permission.CAMERA,
                                ) == PackageManager.PERMISSION_GRANTED
                                if (granted) {
                                    cameraDeniedHint = false
                                    showScanner = true
                                } else {
                                    cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Icon(Icons.Outlined.QrCodeScanner, contentDescription = null)
                            Text(" Сканировать QR партнёра")
                        }

                        if (cameraDeniedHint) {
                            Text(
                                text = "Нет доступа к камере. Разрешите камеру в настройках Android или вставьте ссылку tg2p://pair ниже.",
                                color = MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }

                        OutlinedTextField(
                            value = partnerUriInput,
                            onValueChange = { partnerUriInput = it },
                            label = { Text("Или вставьте ссылку tg2p://pair?...") },
                            maxLines = 3,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedButton(
                            onClick = { onImportPartnerCode(partnerUriInput) },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("Применить код партнёра")
                        }

                        state.pairingError?.let { err ->
                            Text(
                                text = err,
                                color = MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }

                        state.importedPartnerBundle?.let { bundle ->
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.CheckCircle,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.secondary,
                                    modifier = Modifier.size(18.dp),
                                )
                                Text(
                                    text = "Ключ партнёра загружен (${bundle.onionAddress.take(14)}...)",
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                        }
                    }
                }

                Button(
                    onClick = onFinalizeMutualExchange,
                    enabled = state.canFinalizeMutualExchange,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(52.dp),
                ) {
                    Text("Сверить контрольный код (SAS)")
                }
            }
            }
        }
    }
}

@Composable
private fun PairedSummarySection(
    partnerName: String,
    emojis: List<String>,
    digits: String,
    onRequestReset: () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(
                imageVector = Icons.Outlined.CheckCircle,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(36.dp),
            )
            Text(
                text = "Пара активна: вы и $partnerName",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center,
            )
            if (emojis.isNotEmpty() || digits.isNotBlank()) {
                Text(
                    text = "Контрольный код вашей пары (SAS):",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (emojis.isNotEmpty()) {
                    Text(
                        text = emojis.joinToString("  "),
                        style = MaterialTheme.typography.headlineMedium,
                        textAlign = TextAlign.Center,
                    )
                }
                if (digits.isNotBlank()) {
                    Text(
                        text = digits,
                        style = MaterialTheme.typography.titleLarge,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
            OutlinedButton(
                onClick = onRequestReset,
                colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Разорвать пару и создать заново")
            }
        }
    }
}

@Composable
private fun SasVerificationSection(
    emojis: List<String>,
    digits: String,
    onConfirmSasMatch: () -> Unit,
    onResetPairing: () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = "Сверка кода безопасности",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
            )
            Text(
                text = "Убедитесь, что у партнёра на экране отображаются точно такие же 4 эмодзи и 6 цифр. Это защищает от подмены ключей.",
                style = MaterialTheme.typography.bodyMedium,
                textAlign = TextAlign.Center,
            )
            Text(
                text = emojis.joinToString("  "),
                style = MaterialTheme.typography.headlineLarge,
                textAlign = TextAlign.Center,
            )
            Text(
                text = digits,
                style = MaterialTheme.typography.headlineMedium,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
            )
            Button(
                onClick = onConfirmSasMatch,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp),
            ) {
                Text("Коды совпадают — активировать")
            }
            OutlinedButton(
                onClick = onResetPairing,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Коды не совпадают / Начать заново")
            }
        }
    }
}
