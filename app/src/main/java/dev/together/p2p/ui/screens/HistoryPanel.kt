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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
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
                val ranges = listOf(6 to "6 ч", 24 to "24 ч", 168 to "7 дн")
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

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = if (replayProgress == null) {
                            "Таймлайн: актуальный вид"
                        } else {
                            "Точка времени: ${fmt.format(Date(targetTimeMs))}"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Medium,
                    )
                    if (replayProgress != null) {
                        TextButton(onClick = { onChangeReplayProgress(null) }) {
                            Icon(Icons.Outlined.Replay, contentDescription = null)
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("В реальное время")
                        }
                    }
                }
                Slider(
                    value = progress,
                    onValueChange = { onChangeReplayProgress(it) },
                    valueRange = 0f..1f,
                )
            }
        }
    }
}
