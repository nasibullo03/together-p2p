package dev.together.p2p.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Favorite
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Replay
import androidx.compose.material.icons.outlined.Route
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Timeline
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.together.p2p.location.HistoryMomentKind
import dev.together.p2p.location.HistoryTimelineSummarizer
import dev.together.p2p.location.RomanticDaySummary
import dev.together.p2p.location.RomanticStatsCalculator
import dev.together.p2p.map.DistanceFormatter
import dev.together.p2p.map.HistoryOwnerFilter
import dev.together.p2p.storage.MovementPointEntity
import dev.together.p2p.ui.theme.SapphireSelf
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun HistoryPanel(
    points: List<MovementPointEntity>,
    filter: HistoryOwnerFilter,
    windowHours: Int,
    replayProgress: Float?,
    onSelectFilter: (HistoryOwnerFilter) -> Unit,
    onSelectWindowHours: (Int) -> Unit,
    onChangeReplayProgress: (Float?) -> Unit,
    onWipeHistory: () -> Unit,
    modifier: Modifier = Modifier,
    summary: RomanticDaySummary = remember(points) { RomanticStatsCalculator.calculateSummary(points) },
    retentionHours: Int = 168,
    showRoutesOnMap: Boolean = false,
    onToggleRoutesOnMap: (Boolean) -> Unit = {},
    movementHistoryEnabled: Boolean = true,
    isInvisiblePaused: Boolean = false,
    onEnableHistoryRecording: () -> Unit = {},
    onOpenRetentionSettings: () -> Unit = {},
    onUpdateRetentionHours: ((Int) -> Unit)? = null,
    externalIsPlaying: Boolean? = null,
    externalPlaybackSpeed: Float? = null,
    externalReplaySnapshot: List<MovementPointEntity>? = null,
    onToggleExternalPlayPause: (() -> Unit)? = null,
    onCycleExternalSpeed: (() -> Unit)? = null,
) {
    var confirmClear by remember { mutableStateOf(false) }
    var showRetentionPicker by remember { mutableStateOf(false) }
    var localIsPlaying by remember { mutableStateOf(false) }
    var localPlaybackSpeed by remember { mutableFloatStateOf(1f) }
    var localPlaybackSnapshot by remember { mutableStateOf<List<MovementPointEntity>?>(null) }

    val useExternal = onToggleExternalPlayPause != null
    val isPlaying = if (useExternal) (externalIsPlaying == true) else localIsPlaying
    val playbackSpeed = if (useExternal) (externalPlaybackSpeed ?: 1f) else localPlaybackSpeed

    val liveSorted = remember(points) { points.sortedBy { it.timestampUtcMs } }
    val activeSorted = if (useExternal) {
        if (isPlaying || externalReplaySnapshot != null) (externalReplaySnapshot ?: liveSorted) else liveSorted
    } else {
        if (isPlaying) (localPlaybackSnapshot ?: liveSorted) else liveSorted
    }
    val keyMoments = remember(liveSorted) { HistoryTimelineSummarizer.buildKeyMoments(liveSorted) }

    val periodTitle = when (windowHours) {
        6 -> "6 ч"
        24 -> "24 ч"
        168 -> "7 дн"
        720 -> "30 дн"
        else -> "$windowHours ч"
    }

    if (showRetentionPicker && onUpdateRetentionHours != null) {
        SingleChoicePickerDialog(
            title = "Срок хранения истории",
            items = listOf(24 to "24 часа", 168 to "7 дней", 720 to "30 дней"),
            selected = retentionHours,
            onSelect = { hrs ->
                onUpdateRetentionHours(hrs)
                showRetentionPicker = false
            },
            onDismiss = { showRetentionPicker = false },
        )
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("Очистить историю перемещений?") },
            text = { Text("Все локально сохранённые маршруты будут удалены без возможности восстановления.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmClear = false
                        localIsPlaying = false
                        localPlaybackSnapshot = null
                        onChangeReplayProgress(null)
                        onWipeHistory()
                    },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                ) {
                    Text("Очистить")
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmClear = false }) { Text("Отмена") }
            },
        )
    }

    if (!useExternal) {
        LaunchedEffect(localIsPlaying) {
            if (!localIsPlaying) {
                localPlaybackSnapshot = null
                return@LaunchedEffect
            }
            val snap = localPlaybackSnapshot ?: liveSorted.also { localPlaybackSnapshot = it }
            if (snap.size < 2) {
                localIsPlaying = false
                return@LaunchedEffect
            }
            var p = if (replayProgress == null || replayProgress >= 0.99f) 0f else replayProgress
            onChangeReplayProgress(p)
            while (localIsPlaying && p < 1f) {
                kotlinx.coroutines.delay(100L)
                p = (p + 0.012f * localPlaybackSpeed).coerceAtMost(1f)
                onChangeReplayProgress(p)
                if (p >= 1f) {
                    localIsPlaying = false
                    localPlaybackSnapshot = null
                }
            }
        }
    }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // 1. Clean header (no clunky raw point count in title)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column {
                Text(
                    text = "Маршрут за $periodTitle",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                )
                if (points.isNotEmpty()) {
                    Text(
                        text = HistoryTimelineSummarizer.pluralPointsRu(points.size),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            IconButton(
                onClick = { confirmClear = true },
                enabled = points.isNotEmpty(),
            ) {
                Icon(Icons.Outlined.DeleteOutline, contentDescription = "Очистить историю")
            }
        }

        // 2. Three clean stat tiles matching map route colors
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            StatTile(
                label = "Вместе",
                value = if (summary.togetherMinutes > 0) {
                    RomanticStatsCalculator.formatDurationRu(summary.togetherMinutes)
                } else {
                    "0 мин"
                },
                accentColor = MaterialTheme.colorScheme.primary,
                modifier = Modifier.weight(1f),
            )
            StatTile(
                label = "Вы",
                value = if (summary.selfDistanceMeters >= 50.0) {
                    DistanceFormatter.formatDistance(summary.selfDistanceMeters)
                } else {
                    "—"
                },
                accentColor = SapphireSelf,
                modifier = Modifier.weight(1f),
            )
            StatTile(
                label = "Партнёр",
                value = if (summary.partnerDistanceMeters >= 50.0) {
                    DistanceFormatter.formatDistance(summary.partnerDistanceMeters)
                } else {
                    "—"
                },
                accentColor = MaterialTheme.colorScheme.secondary,
                modifier = Modifier.weight(1f),
            )
        }

        // 3. Inline route toggle + color legend directly inside History
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = MaterialTheme.colorScheme.surfaceVariant,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onToggleRoutesOnMap(!showRoutesOnMap) }
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            Icons.Outlined.Timeline,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            text = "Линии маршрута на карте",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                    Switch(checked = showRoutesOnMap, onCheckedChange = onToggleRoutesOnMap)
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    LegendDot(color = SapphireSelf, text = "Вы")
                    LegendDot(color = MaterialTheme.colorScheme.primary, text = "Партнёр")
                    LegendDot(color = MaterialTheme.colorScheme.onSurfaceVariant, text = "Пауза / оффлайн")
                }
            }
        }

        // 4. Filter + Period controls
        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
            val options = HistoryOwnerFilter.entries
            options.forEachIndexed { index, opt ->
                SegmentedButton(
                    selected = filter == opt,
                    onClick = {
                        localIsPlaying = false
                        localPlaybackSnapshot = null
                        onSelectFilter(opt)
                    },
                    shape = SegmentedButtonDefaults.itemShape(index = index, count = options.size),
                ) {
                    Text(opt.labelRu, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 12.sp)
                }
            }
        }

        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            listOf(6 to "6 ч", 24 to "24 ч", 168 to "7 дн", 720 to "30 дн").forEach { (hrs, label) ->
                val lockedByRetention = hrs > retentionHours
                FilterChip(
                    selected = windowHours == hrs,
                    onClick = {
                        localIsPlaying = false
                        localPlaybackSnapshot = null
                        onSelectWindowHours(hrs)
                    },
                    label = {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(3.dp),
                        ) {
                            if (lockedByRetention) {
                                Icon(Icons.Outlined.Lock, contentDescription = null, modifier = Modifier.size(13.dp))
                            }
                            Text(label, maxLines = 1, fontSize = 12.sp)
                        }
                    },
                )
            }
        }

        if (windowHours > retentionHours) {
            val retText = when (retentionHours) {
                24 -> "24 часа"
                168 -> "7 дней"
                else -> "$retentionHours ч"
            }
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.7f),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "Срок хранения: $retText",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(
                        onClick = {
                            if (onUpdateRetentionHours != null) {
                                showRetentionPicker = true
                            } else {
                                onOpenRetentionSettings()
                            }
                        },
                    ) {
                        Text("Изменить срок", fontSize = 12.sp)
                    }
                }
            }
        }

        // 5. Smart empty state OR true time-based replay timeline + key moments
        if (activeSorted.isEmpty()) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceVariant,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(
                        Icons.Outlined.Route,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(28.dp),
                    )
                    val titleText = when {
                        !movementHistoryEnabled -> "Запись маршрутов выключена"
                        isInvisiblePaused -> "Включён режим Невидимки"
                        else -> "Пока нет записей за $periodTitle"
                    }
                    val descText = when {
                        !movementHistoryEnabled -> "Включите историю, чтобы видеть пройденный путь даже после оффлайн-пауз."
                        isInvisiblePaused -> "Новые точки не сохраняются, пока активна пауза."
                        else -> "Точки появятся автоматически после первых перемещений — всё хранится только в зашифрованной памяти телефона."
                    }
                    Text(titleText, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    Text(
                        text = descText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (!movementHistoryEnabled) {
                        TextButton(onClick = onEnableHistoryRecording) {
                            Text("Включить запись")
                        }
                    }
                }
            }
        } else {
            val bounds = HistoryTimelineSummarizer.timeWindowBounds(activeSorted)
            val progress = replayProgress ?: 1f
            val targetTimeMs = HistoryTimelineSummarizer.progressToTimestampMs(activeSorted, progress)
                ?: activeSorted.last().timestampUtcMs
            val timeFmt = remember { SimpleDateFormat("HH:mm", Locale.getDefault()) }
            val fullFmt = remember { SimpleDateFormat("dd MMM, HH:mm", Locale.getDefault()) }

            Card(
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            IconButton(
                                onClick = {
                                    if (onToggleExternalPlayPause != null) {
                                        onToggleExternalPlayPause()
                                    } else {
                                        if (!localIsPlaying) {
                                            localPlaybackSnapshot = liveSorted
                                        }
                                        localIsPlaying = !localIsPlaying
                                    }
                                },
                            ) {
                                Icon(
                                    imageVector = if (isPlaying) Icons.Outlined.Pause else Icons.Outlined.PlayArrow,
                                    contentDescription = if (isPlaying) "Пауза" else "Воспроизвести",
                                )
                            }
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = if (replayProgress != null) {
                                    MaterialTheme.colorScheme.primaryContainer
                                } else {
                                    MaterialTheme.colorScheme.surface
                                },
                            ) {
                                Text(
                                    text = if (replayProgress == null) {
                                        "Сейчас"
                                    } else {
                                        fullFmt.format(Date(targetTimeMs))
                                    },
                                    style = MaterialTheme.typography.labelMedium,
                                    color = if (replayProgress != null) {
                                        MaterialTheme.colorScheme.onPrimaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.onSurface
                                    },
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                )
                            }
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            FilterChip(
                                selected = false,
                                onClick = {
                                    if (onCycleExternalSpeed != null) {
                                        onCycleExternalSpeed()
                                    } else {
                                        localPlaybackSpeed = when (localPlaybackSpeed) {
                                            1f -> 2f
                                            2f -> 4f
                                            else -> 1f
                                        }
                                    }
                                },
                                label = { Text("${playbackSpeed.toInt()}×", fontSize = 12.sp) },
                            )
                            if (replayProgress != null) {
                                IconButton(
                                    onClick = {
                                        localIsPlaying = false
                                        localPlaybackSnapshot = null
                                        onChangeReplayProgress(null)
                                    },
                                ) {
                                    Icon(Icons.Outlined.Replay, contentDescription = "Вернуться к текущему моменту")
                                }
                            }
                        }
                    }
                    Slider(
                        value = progress,
                        onValueChange = {
                            localIsPlaying = false
                            localPlaybackSnapshot = null
                            onChangeReplayProgress(it)
                        },
                        valueRange = 0f..1f,
                    )
                    if (bounds != null) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = timeFmt.format(Date(bounds.first)),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                text = "Сейчас (${timeFmt.format(Date(bounds.second))})",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }

            if (keyMoments.isNotEmpty()) {
                Text(
                    text = "Ключевые моменты",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                )
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    keyMoments.take(6).forEach { moment ->
                        val (icon, tint) = when (moment.kind) {
                            HistoryMomentKind.TOGETHER -> Icons.Outlined.Favorite to MaterialTheme.colorScheme.primary
                            HistoryMomentKind.MOVING -> Icons.Outlined.Route to SapphireSelf
                            HistoryMomentKind.GAP_OFFLINE -> Icons.Outlined.Schedule to MaterialTheme.colorScheme.onSurfaceVariant
                        }
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    localIsPlaying = false
                                    localPlaybackSnapshot = null
                                    onChangeReplayProgress(moment.progressAtStart)
                                },
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 9.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(18.dp))
                                Text(
                                    text = moment.labelRu,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.Medium,
                                    modifier = Modifier.weight(1f),
                                )
                                Text(
                                    text = timeFmt.format(Date(moment.startTsMs)),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StatTile(
    label: String,
    value: String,
    accentColor: Color,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(accentColor),
                )
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
            Text(
                text = value,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun LegendDot(color: Color, text: String) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(color),
        )
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            fontSize = 12.sp,
        )
    }
}
