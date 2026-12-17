package dev.together.p2p.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Replay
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
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.together.p2p.location.RomanticStatsCalculator
import dev.together.p2p.map.DistanceFormatter
import dev.together.p2p.map.HistoryOwnerFilter
import dev.together.p2p.storage.MovementPointEntity
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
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
) {
    var confirmClear by remember { mutableStateOf(false) }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("Очистить историю перемещений?") },
            text = { Text("Все локально сохранённые маршруты будут удалены без возможности восстановления.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmClear = false
                        onChangeReplayProgress(null)
                        onWipeHistory()
                    },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                ) {
                    Text("Очистить")
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmClear = false }) {
                    Text("Отмена")
                }
            },
        )
    }

    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "История маршрутов (${points.size} точек)",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                )
                IconButton(onClick = { confirmClear = true }, enabled = points.isNotEmpty()) {
                    Icon(Icons.Outlined.DeleteOutline, contentDescription = "Очистить историю")
                }
            }

            if (points.isNotEmpty()) {
                val summary = remember(points) { RomanticStatsCalculator.calculateSummary(points) }
                val summaryText = buildString {
                    if (summary.togetherMinutes > 0) {
                        append("Вместе: ${RomanticStatsCalculator.formatDurationRu(summary.togetherMinutes)}")
                    } else {
                        append("Вместе за период: 0 мин")
                    }
                    if (summary.selfDistanceMeters >= 50.0) {
                        append(" · Вы: ${DistanceFormatter.formatDistance(summary.selfDistanceMeters)}")
                    }
                    if (summary.partnerDistanceMeters >= 50.0) {
                        append(" · Партнёр: ${DistanceFormatter.formatDistance(summary.partnerDistanceMeters)}")
                    }
                }
                Text(
                    text = summaryText,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.SemiBold,
                )
            }

            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                val options = HistoryOwnerFilter.entries
                options.forEachIndexed { index, opt ->
                    SegmentedButton(
                        selected = filter == opt,
                        onClick = { onSelectFilter(opt) },
                        shape = SegmentedButtonDefaults.itemShape(index = index, count = options.size),
                    ) {
                        Text(opt.labelRu, maxLines = 1)
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val ranges = listOf(6 to "6 ч", 24 to "24 ч", 168 to "7 дн", 720 to "30 дн")
                ranges.forEach { (hrs, label) ->
                    FilterChip(
                        selected = windowHours == hrs,
                        onClick = { onSelectWindowHours(hrs) },
                        label = { Text(label) },
                    )
                }
            }

            if (points.isEmpty()) {
                Text(
                    text = "Точки маршрута записываются автоматически — в том числе без интернета — и синхронизируются при восстановлении связи.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                val sorted = remember(points) { points.sortedBy { it.timestampUtcMs } }
                val progress = replayProgress ?: 1f
                val targetIndex = ((sorted.size - 1) * progress).roundToInt().coerceIn(0, sorted.lastIndex)
                val targetTimeMs = sorted[targetIndex].timestampUtcMs
                val fmt = remember { SimpleDateFormat("dd MMM, HH:mm", Locale.getDefault()) }
                var isPlaying by remember { mutableStateOf(false) }

                LaunchedEffect(isPlaying, points.size) {
                    if (!isPlaying) return@LaunchedEffect
                    var p = if (replayProgress == null || replayProgress >= 0.99f) 0f else replayProgress
                    onChangeReplayProgress(p)
                    while (isPlaying && p < 1f) {
                        kotlinx.coroutines.delay(140L)
                        p = (p + 0.02f).coerceAtMost(1f)
                        onChangeReplayProgress(p)
                        if (p >= 1f) {
                            isPlaying = false
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        IconButton(onClick = { isPlaying = !isPlaying }) {
                            Icon(
                                imageVector = if (isPlaying) Icons.Outlined.Pause else Icons.Outlined.PlayArrow,
                                contentDescription = if (isPlaying) "Пауза" else "Воспроизвести маршрут",
                            )
                        }
                        Text(
                            text = if (replayProgress == null) {
                                "Таймлайн: актуальный вид"
                            } else {
                                "Точка: ${fmt.format(Date(targetTimeMs))}"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                    if (replayProgress != null) {
                        TextButton(
                            onClick = {
                                isPlaying = false
                                onChangeReplayProgress(null)
                            },
                        ) {
                            Icon(Icons.Outlined.Replay, contentDescription = null)
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Сейчас")
                        }
                    }
                }
                Slider(
                    value = progress,
                    onValueChange = {
                        isPlaying = false
                        onChangeReplayProgress(it)
                    },
                    valueRange = 0f..1f,
                )
            }
        }
    }
}
