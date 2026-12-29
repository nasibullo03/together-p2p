package dev.together.p2p.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CenterFocusStrong
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Place
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.together.p2p.storage.SharedPlaceEntity
import java.util.Locale
import kotlin.math.roundToInt

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MoodNoteDialog(
    initialEmoji: String,
    initialText: String,
    onSave: (emoji: String, text: String, ttlHours: Int) -> Unit,
    onClear: () -> Unit,
    onDismiss: () -> Unit,
    partnerSupportsV3: Boolean = true,
) {
    val emojis = listOf("💕", "☕", "🚗", "🫂", "🌙", "🎧", "😴", "✨")
    val presets = listOf(
        "☕" to "Пью кофе",
        "🚗" to "Еду к тебе",
        "💕" to "Скучаю по тебе",
        "😴" to "Немного устала",
    )
    var emoji by remember { mutableStateOf(initialEmoji.ifBlank { "💕" }) }
    var text by remember { mutableStateOf(initialText) }
    var ttlHours by remember { mutableIntStateOf(8) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Настроение для двоих") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text("Короткая заметка над вашей карточкой:", style = MaterialTheme.typography.bodySmall)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    presets.forEach { (e, label) ->
                        FilterChip(
                            selected = emoji == e && text == label,
                            onClick = {
                                emoji = e
                                text = label
                            },
                            label = { Text("$e $label") },
                        )
                    }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    emojis.forEach { candidate ->
                        FilterChip(
                            selected = emoji == candidate,
                            onClick = { emoji = candidate },
                            label = { Text(candidate) },
                        )
                    }
                }
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it.take(64) },
                    label = { Text("Текст (до 64 символов)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Срок:", style = MaterialTheme.typography.labelMedium)
                    listOf(2, 8, 24).forEach { hrs ->
                        FilterChip(
                            selected = ttlHours == hrs,
                            onClick = { ttlHours = hrs },
                            label = { Text("$hrs ч") },
                        )
                    }
                }
                if (!partnerSupportsV3) {
                    Text(
                        text = "Партнёр использует v1.4 — статус настроения отобразится у него после обновления до v1.5+.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    if (text.isBlank()) {
                        onClear()
                    } else {
                        onSave(emoji, text, ttlHours)
                    }
                    onDismiss()
                },
            ) {
                Text("Сохранить")
            }
        },
        dismissButton = {
            Row {
                if (initialText.isNotBlank()) {
                    TextButton(
                        onClick = {
                            onClear()
                            onDismiss()
                        },
                        colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    ) {
                        Text("Убрать")
                    }
                }
                TextButton(onClick = onDismiss) { Text("Отмена") }
            }
        },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SharedPlacesDialog(
    places: List<SharedPlaceEntity>,
    draftLatLng: Pair<Double, Double>?,
    selfLatLng: Pair<Double, Double>?,
    partnerLatLng: Pair<Double, Double>?,
    onAddPlace: (name: String, emoji: String, lat: Double, lng: Double, radiusMeters: Float) -> Unit,
    onUpdatePlace: (placeId: String, name: String, emoji: String, radiusMeters: Float) -> Unit = { _, _, _, _ -> },
    onDeletePlace: (String) -> Unit,
    onFocusPlace: (SharedPlaceEntity) -> Unit,
    onDismiss: () -> Unit,
    partnerSupportsV3: Boolean = true,
) {
    val templates = listOf("🏠" to "Дом", "💼" to "Работа", "☕" to "Наше кафе", "❤️" to "Наше место")
    var emoji by remember { mutableStateOf("🏠") }
    var name by remember { mutableStateOf(if (draftLatLng != null) "Наше место" else "") }
    var radiusMeters by remember { mutableFloatStateOf(120f) }
    var editingPlaceId by remember { mutableStateOf<String?>(null) }
    var useSelfCoord by remember(draftLatLng, selfLatLng, partnerLatLng) {
        mutableStateOf(selfLatLng != null || partnerLatLng == null)
    }

    val chosenCoord = draftLatLng ?: if (useSelfCoord) (selfLatLng ?: partnerLatLng) else (partnerLatLng ?: selfLatLng)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Наши места 📌") },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (places.isEmpty()) {
                    Text(
                        text = "Отметьте общие точки (Дом, Работа, любимое кафе) — оба увидите их на карте, и сможете получать локальные уведомления о прибытии.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    places.forEach { place ->
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    onFocusPlace(place)
                                    onDismiss()
                                },
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 10.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(place.emoji, modifier = Modifier.padding(end = 8.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(place.name, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                                    Text(
                                        text = "Радиус ${place.radiusMeters.roundToInt()} м · на карте",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Icon(
                                    Icons.Outlined.CenterFocusStrong,
                                    contentDescription = "Показать на карте",
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.padding(end = 4.dp),
                                )
                                IconButton(
                                    onClick = {
                                        editingPlaceId = place.placeId
                                        name = place.name
                                        emoji = place.emoji
                                        radiusMeters = place.radiusMeters.coerceIn(50f, 500f)
                                    },
                                ) {
                                    Icon(Icons.Outlined.Edit, contentDescription = "Редактировать место")
                                }
                                IconButton(
                                    onClick = {
                                        if (editingPlaceId == place.placeId) {
                                            editingPlaceId = null
                                            name = ""
                                            emoji = "🏠"
                                            radiusMeters = 120f
                                        }
                                        onDeletePlace(place.placeId)
                                    },
                                ) {
                                    Icon(Icons.Outlined.DeleteOutline, contentDescription = "Удалить место")
                                }
                            }
                        }
                    }
                    HorizontalDivider()
                }

                Text(
                    if (editingPlaceId != null) "Изменить место:" else "Добавить новое место:",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    templates.forEach { (e, n) ->
                        FilterChip(
                            selected = emoji == e && name == n,
                            onClick = {
                                emoji = e
                                name = n
                            },
                            label = { Text("$e $n") },
                        )
                    }
                }
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it.take(32) },
                    label = { Text("Название") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (draftLatLng != null) {
                    Text(
                        text = "Точка с карты: ${String.format(Locale.US, "%.4f, %.4f", draftLatLng.first, draftLatLng.second)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (selfLatLng != null) {
                            FilterChip(
                                selected = useSelfCoord,
                                onClick = { useSelfCoord = true },
                                label = { Text("Где я") },
                            )
                        }
                        if (partnerLatLng != null) {
                            FilterChip(
                                selected = !useSelfCoord,
                                onClick = { useSelfCoord = false },
                                label = { Text("Где партнёр") },
                            )
                        }
                    }
                    if (chosenCoord == null) {
                        Text(
                            text = "Зажмите любую точку на карте или дождитесь GPS, чтобы выбрать координаты.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
                Column {
                    Text("Радиус срабатывания: ${radiusMeters.roundToInt()} м", style = MaterialTheme.typography.labelMedium)
                    Slider(
                        value = radiusMeters,
                        onValueChange = { radiusMeters = it },
                        valueRange = 50f..500f,
                    )
                }
                if (!partnerSupportsV3) {
                    Text(
                        text = "Партнёр на v1.4 — общие места синхронизируются, как только оба обновитесь до v1.5+.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                OutlinedButton(
                    onClick = {
                        val editId = editingPlaceId
                        if (editId != null) {
                            onUpdatePlace(editId, name.ifBlank { "Наше место" }, emoji, radiusMeters)
                            editingPlaceId = null
                            name = ""
                        } else {
                            val c = chosenCoord ?: return@OutlinedButton
                            onAddPlace(name.ifBlank { "Наше место" }, emoji, c.first, c.second, radiusMeters)
                            name = ""
                        }
                    },
                    enabled = editingPlaceId != null || chosenCoord != null,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(Icons.Outlined.Place, contentDescription = null)
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(if (editingPlaceId != null) "Сохранить изменения" else "Сохранить место")
                }
                if (editingPlaceId != null) {
                    TextButton(
                        onClick = {
                            editingPlaceId = null
                            name = ""
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Отмена редактирования")
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Готово") }
        },
    )
}
