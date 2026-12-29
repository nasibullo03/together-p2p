package dev.together.p2p.ui.screens

import android.content.Intent
import android.graphics.Bitmap
import androidx.core.net.toUri
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.BatteryChargingFull
import androidx.compose.material.icons.outlined.BatteryStd
import androidx.compose.material.icons.outlined.Bolt
import androidx.compose.material.icons.outlined.Directions
import androidx.compose.material.icons.outlined.Favorite
import androidx.compose.material.icons.outlined.Mood
import androidx.compose.material.icons.outlined.MoreHoriz
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.Place
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material.icons.outlined.WavingHand
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.together.p2p.location.GeoMath
import dev.together.p2p.location.RomanticStatsCalculator
import dev.together.p2p.location.TrackingMode
import dev.together.p2p.map.DistanceFormatter
import dev.together.p2p.map.HistoryOwnerFilter
import dev.together.p2p.map.MapProximityPolicy
import dev.together.p2p.protocol.ActivityState
import dev.together.p2p.protocol.PulseType
import dev.together.p2p.ui.AppUiState
import dev.together.p2p.ui.PairingStep
import dev.together.p2p.ui.theme.EmeraldOnline
import dev.together.p2p.ui.theme.SapphireSelf
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

enum class PartnerSheetAnchor {
    PEEK,
    HALF,
    EXPANDED,
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun PartnerBottomSheet(
    state: AppUiState,
    sheetAnchor: PartnerSheetAnchor,
    onChangeSheetAnchor: (PartnerSheetAnchor) -> Unit,
    partnerBitmap: Bitmap?,
    showRoutesOnMap: Boolean,
    onToggleRoutesOnMap: (Boolean) -> Unit,
    onPingPartner: () -> Unit,
    onSendPulse: (PulseType) -> Unit,
    onSelectTrackingMode: (TrackingMode, Long?) -> Unit,
    onSelectHistoryFilter: (HistoryOwnerFilter) -> Unit,
    onSelectHistoryWindowHours: (Int) -> Unit,
    onChangeHistoryReplay: (Float?) -> Unit,
    onWipeHistory: () -> Unit,
    onEnableHistoryRecording: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenPairing: () -> Unit,
    onOpenMoodDialog: () -> Unit,
    onOpenPlacesDialog: () -> Unit,
    modifier: Modifier = Modifier,
    onUpdateHistoryRetentionHours: ((Int) -> Unit)? = null,
    useExternalReplayControls: Boolean = false,
    onToggleHistoryReplayPlay: () -> Unit = {},
    onCycleHistoryReplaySpeed: () -> Unit = {},
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val stepDragPx = remember(density) { with(density) { 24.dp.toPx() } }
    val fastDragPx = remember(density) { with(density) { 105.dp.toPx() } }
    val nestedStepPx = remember(density) { with(density) { 36.dp.toPx() } }
    val nestedFastPx = remember(density) { with(density) { 120.dp.toPx() } }
    var emotionsExpanded by remember { mutableStateOf(false) }
    var selectedTab by remember { mutableIntStateOf(0) } // 0 = История, 1 = Для двоих
    var showNavPrivacyConfirm by remember { mutableStateOf(false) }
    var dragAccumulated by remember { mutableFloatStateOf(0f) }
    var nestedPullDown by remember { mutableFloatStateOf(0f) }
    val latestOnChangeAnchor by rememberUpdatedState(onChangeSheetAnchor)
    val historyScrollState = rememberScrollState()
    val forTwoScrollState = rememberScrollState()
    val activeScrollState = if (selectedTab == 0) historyScrollState else forTwoScrollState

    val sheetNestedScroll = remember(selectedTab, nestedStepPx, nestedFastPx) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (available.y < 0f && source == NestedScrollSource.UserInput) {
                    nestedPullDown = 0f
                }
                return Offset.Zero
            }

            override fun onPostScroll(
                consumed: Offset,
                available: Offset,
                source: NestedScrollSource,
            ): Offset {
                if (available.y > 0f && source == NestedScrollSource.UserInput) {
                    nestedPullDown += available.y
                    return available
                }
                if (consumed.y < 0f) {
                    nestedPullDown = 0f
                }
                return Offset.Zero
            }

            override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
                val activeScroll = if (selectedTab == 0) historyScrollState.value else forTwoScrollState.value
                val fastCollapse = (activeScroll == 0 && available.y > 2_200f) || nestedPullDown > nestedFastPx
                when {
                    fastCollapse -> {
                        nestedPullDown = 0f
                        latestOnChangeAnchor(PartnerSheetAnchor.PEEK)
                    }
                    nestedPullDown > nestedStepPx || (activeScroll == 0 && available.y > 1_100f) -> {
                        nestedPullDown = 0f
                        latestOnChangeAnchor(PartnerSheetAnchor.HALF)
                    }
                    else -> nestedPullDown = 0f
                }
                return Velocity.Zero
            }
        }
    }

    val sheetVerticalDrag = Modifier.pointerInput(sheetAnchor, stepDragPx, fastDragPx) {
        detectVerticalDragGestures(
            onDragStart = { dragAccumulated = 0f },
            onVerticalDrag = { _, dragAmount -> dragAccumulated += dragAmount },
            onDragEnd = {
                when {
                    dragAccumulated > fastDragPx -> {
                        onChangeSheetAnchor(PartnerSheetAnchor.PEEK)
                    }
                    dragAccumulated > stepDragPx -> {
                        val next = when (sheetAnchor) {
                            PartnerSheetAnchor.EXPANDED -> PartnerSheetAnchor.HALF
                            PartnerSheetAnchor.HALF -> PartnerSheetAnchor.PEEK
                            PartnerSheetAnchor.PEEK -> PartnerSheetAnchor.PEEK
                        }
                        onChangeSheetAnchor(next)
                    }
                    dragAccumulated < -stepDragPx -> {
                        val next = when (sheetAnchor) {
                            PartnerSheetAnchor.PEEK -> PartnerSheetAnchor.HALF
                            PartnerSheetAnchor.HALF -> PartnerSheetAnchor.EXPANDED
                            PartnerSheetAnchor.EXPANDED -> PartnerSheetAnchor.EXPANDED
                        }
                        onChangeSheetAnchor(next)
                    }
                }
                dragAccumulated = 0f
            },
        )
    }

    val partner = state.partnerState
    var nowTickMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(partner?.lastSeenUtcMs) {
        while (true) {
            nowTickMs = System.currentTimeMillis()
            delay(15_000L)
        }
    }

    if (showNavPrivacyConfirm && partner?.lat != null && partner.lng != null) {
        AlertDialog(
            onDismissRequest = { showNavPrivacyConfirm = false },
            title = { Text("Открыть в навигаторе?") },
            text = {
                Text("Координаты партнёра будут переданы выбранному внешнему приложению карт (Google Maps, Яндекс, OsmAnd и др.). Продолжить?")
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showNavPrivacyConfirm = false
                        val lat = partner.lat
                        val lng = partner.lng
                        val label = android.net.Uri.encode(partner.displayName.ifBlank { "Партнёр" })
                        val geoUri = "geo:$lat,$lng?q=$lat,$lng($label)".toUri()
                        runCatching {
                            context.startActivity(Intent(Intent.ACTION_VIEW, geoUri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        }
                    },
                ) {
                    Text("Открыть")
                }
            },
            dismissButton = {
                TextButton(onClick = { showNavPrivacyConfirm = false }) { Text("Отмена") }
            },
        )
    }

    Surface(
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 6.dp,
        shadowElevation = 14.dp,
        modifier = modifier
            .fillMaxWidth()
            .testTag("partner_sheet_root")
            .animateContentSize(animationSpec = spring(stiffness = Spring.StiffnessMediumLow)),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding(),
        ) {
            // Draggable header zone (drag handle + partner summary)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .then(sheetVerticalDrag)
                    .clickable(onClickLabel = "Развернуть или свернуть панель") {
                        val next = when (sheetAnchor) {
                            PartnerSheetAnchor.PEEK -> PartnerSheetAnchor.HALF
                            PartnerSheetAnchor.HALF -> PartnerSheetAnchor.PEEK
                            PartnerSheetAnchor.EXPANDED -> PartnerSheetAnchor.HALF
                        }
                        onChangeSheetAnchor(next)
                    }
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    modifier = Modifier
                        .width(40.dp)
                        .height(4.dp)
                        .clip(RoundedCornerShape(50))
                        .background(MaterialTheme.colorScheme.outlineVariant)
                        .semantics {
                            contentDescription = "Полоса перетаскивания панели партнёра"
                            role = Role.Button
                        },
                )

                if (state.pairingStep != PairingStep.PAIRED) {
                    Button(
                        onClick = onOpenPairing,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Завершить сопряжение пары")
                    }
                } else {
                    val distanceMeters = remember(state.selfLat, state.selfLng, partner?.lat, partner?.lng) {
                        val sLat = state.selfLat
                        val sLng = state.selfLng
                        val pLat = partner?.lat
                        val pLng = partner?.lng
                        if (sLat != null && sLng != null && pLat != null && pLng != null) {
                            GeoMath.distanceMeters(sLat, sLng, pLat, pLng)
                        } else null
                    }
                    val isTogether = !state.settings.appSettings.isInvisiblePaused &&
                        partner?.isPaused == false &&
                        distanceMeters != null &&
                        distanceMeters <= MapProximityPolicy.TOGETHER_DISTANCE_METERS
                    val pName = partner?.displayName?.ifBlank { "Партнёр" } ?: "Ожидание партнёра…"
                    val currentLocalDayKey = nowTickMs / 60_000L
                    val daysTogether = remember(state.settings.appSettings.relationshipStartEpochDay, currentLocalDayKey) {
                        RomanticStatsCalculator.calculateRelationshipDays(state.settings.appSettings.relationshipStartEpochDay)
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(44.dp)
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.surfaceVariant)
                                .border(
                                    2.dp,
                                    if (state.peerConnected || state.presenceOnline) EmeraldOnline else MaterialTheme.colorScheme.primary,
                                    CircleShape,
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (partnerBitmap != null) {
                                Image(
                                    bitmap = partnerBitmap.asImageBitmap(),
                                    contentDescription = pName,
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier.fillMaxSize(),
                                )
                            } else {
                                val ch = pName.trim().firstOrNull()?.uppercaseChar()?.toString()
                                if (ch != null) {
                                    Text(ch, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                                } else {
                                    Icon(Icons.Outlined.Person, contentDescription = null)
                                }
                            }
                        }

                        Column(modifier = Modifier.weight(1f)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = if (isTogether) "Вы и $pName рядом" else pName,
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false),
                                )
                                if (daysTogether != null && sheetAnchor != PartnerSheetAnchor.PEEK) {
                                    Surface(
                                        shape = CircleShape,
                                        color = MaterialTheme.colorScheme.primaryContainer,
                                    ) {
                                        Text(
                                            text = "💞 $daysTogether дн.",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                                            fontSize = 12.sp,
                                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                                        )
                                    }
                                }
                            }
                            val distLabel = when {
                                partner?.isPaused == true -> "Режим невидимки"
                                distanceMeters == null -> "Нет координат"
                                isTogether -> "♥ Вместе (${DistanceFormatter.formatDistance(distanceMeters)})"
                                else -> "${DistanceFormatter.formatDistance(distanceMeters)} • ${
                                    DistanceFormatter.formatRelativeAge(partner?.lastSeenUtcMs ?: 0L, nowTickMs)
                                }"
                            }
                            val actSuffix = when (partner?.activityState) {
                                ActivityState.WALKING.name -> " · Пешком"
                                ActivityState.MOVING.name -> " · В пути"
                                else -> ""
                            }
                            val placeSuffix = partner?.takeIf { !it.isPaused && !it.currentPlaceName.isNullOrBlank() }?.let {
                                " · ${it.currentPlaceEmoji.orEmpty().ifBlank { "📍" }} ${it.currentPlaceName}"
                            }.orEmpty()
                            Text(
                                text = "$distLabel$actSuffix$placeSuffix",
                                style = MaterialTheme.typography.bodySmall,
                                color = if (isTogether) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                fontWeight = if (isTogether) FontWeight.SemiBold else FontWeight.Normal,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }

                        partner?.batteryPct?.let { pct ->
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(MaterialTheme.colorScheme.surfaceVariant)
                                    .padding(horizontal = 6.dp, vertical = 4.dp)
                                    .semantics(mergeDescendants = true) {
                                        contentDescription = "Заряд батареи партнёра: $pct%" +
                                            if (partner.isCharging) ", заряжается" else ""
                                    },
                            ) {
                                Icon(
                                    imageVector = if (partner.isCharging) Icons.Outlined.BatteryChargingFull else Icons.Outlined.BatteryStd,
                                    contentDescription = null,
                                    modifier = Modifier.size(14.dp),
                                    tint = if (pct <= 15 && !partner.isCharging) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                                )
                                Text(text = "$pct%", style = MaterialTheme.typography.labelSmall, fontSize = 12.sp)
                            }
                        }

                        if (sheetAnchor == PartnerSheetAnchor.PEEK) {
                            FilledTonalIconButton(onClick = { onSendPulse(PulseType.MISS_YOU) }) {
                                Icon(
                                    Icons.Outlined.Favorite,
                                    contentDescription = "Скучаю",
                                    tint = MaterialTheme.colorScheme.primary,
                                )
                            }
                        }
                    }
                }
            }

            // HALF & EXPANDED controls
            if (state.pairingStep == PairingStep.PAIRED && sheetAnchor != PartnerSheetAnchor.PEEK) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .then(sheetVerticalDrag)
                        .padding(horizontal = 16.dp)
                        .padding(bottom = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    val activeMood = partner?.moodText?.takeIf {
                        it.isNotBlank() && (partner.moodExpiresAtUtcMs == 0L || partner.moodExpiresAtUtcMs > nowTickMs)
                    }
                    if (activeMood != null) {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.72f),
                        ) {
                            Text(
                                text = "${partner.moodEmoji.orEmpty().ifBlank { "💭" }} $activeMood",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                            )
                        }
                    }

                    // Row 1: Unified primary quick actions + "Ещё" for all other pulses
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Button(
                            onClick = { onSendPulse(PulseType.MISS_YOU) },
                            modifier = Modifier.weight(1.1f),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 10.dp),
                        ) {
                            Icon(Icons.Outlined.Favorite, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Скучаю", maxLines = 1, fontSize = 13.sp)
                        }
                        FilledTonalButton(
                            onClick = { onSendPulse(PulseType.WAVE) },
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 10.dp),
                        ) {
                            Icon(Icons.Outlined.WavingHand, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Привет", maxLines = 1, fontSize = 13.sp)
                        }
                        OutlinedButton(
                            onClick = onPingPartner,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                        ) {
                            Icon(Icons.Outlined.Refresh, contentDescription = "Пинг", modifier = Modifier.size(16.dp))
                        }
                        OutlinedButton(
                            onClick = { emotionsExpanded = !emotionsExpanded },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                        ) {
                            Icon(Icons.Outlined.MoreHoriz, contentDescription = "Ещё импульсы", modifier = Modifier.size(18.dp))
                        }
                    }

                    AnimatedVisibility(
                        visible = emotionsExpanded,
                        enter = expandVertically() + fadeIn(),
                        exit = shrinkVertically() + fadeOut(),
                    ) {
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            listOf(
                                PulseType.HUG to "Обнять 🫂",
                                PulseType.THINKING_OF_YOU to "Думаю ✨",
                                PulseType.GOOD_NIGHT to "Ночи 🌙",
                                PulseType.WHERE_ARE_YOU to "Как ты? 📍",
                            ).forEach { (kind, label) ->
                                FilterChip(
                                    selected = false,
                                    onClick = {
                                        emotionsExpanded = false
                                        onSendPulse(kind)
                                    },
                                    label = { Text(label, maxLines = 1, fontSize = 12.sp) },
                                )
                            }
                        }
                    }

                    // Row 2: 3-Mode Tracking Toolbox + Timed Invisible Pause (FEAT-02)
                    val currentMode = state.settings.activeTrackingMode
                    val modeOptions = listOf(
                        Triple(TrackingMode.BALANCED_BACKGROUND, "Обычный", Icons.Outlined.Schedule),
                        Triple(TrackingMode.LIVE, "Лайв", Icons.Outlined.Bolt),
                        Triple(TrackingMode.PAUSED, "Невидимка", Icons.Outlined.VisibilityOff),
                    )
                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                        modeOptions.forEachIndexed { idx, (mode, title, icon) ->
                            SegmentedButton(
                                selected = currentMode == mode,
                                onClick = { onSelectTrackingMode(mode, null) },
                                shape = SegmentedButtonDefaults.itemShape(index = idx, count = modeOptions.size),
                                icon = { Icon(icon, contentDescription = null, modifier = Modifier.size(15.dp)) },
                            ) {
                                Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 12.sp)
                            }
                        }
                    }

                    if (currentMode == TrackingMode.PAUSED) {
                        val untilMs = state.settings.appSettings.invisibleUntilUtcMs
                        val timeFmt = remember { SimpleDateFormat("HH:mm", Locale.getDefault()) }
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            listOf(
                                3_600_000L to "1 ч",
                                3 * 3_600_000L to "3 ч",
                                millisUntilMorning() to "До утра",
                            ).forEach { (durMs, lbl) ->
                                FilterChip(
                                    selected = false,
                                    onClick = { onSelectTrackingMode(TrackingMode.PAUSED, durMs) },
                                    label = { Text(lbl, fontSize = 12.sp) },
                                )
                            }
                            if (untilMs > nowTickMs) {
                                FilterChip(
                                    selected = true,
                                    onClick = { onSelectTrackingMode(TrackingMode.PAUSED, null) },
                                    label = { Text("До ~${timeFmt.format(Date(untilMs))}", fontSize = 12.sp) },
                                )
                            }
                        }
                    }

                    if (sheetAnchor == PartnerSheetAnchor.HALF) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            TextButton(
                                onClick = {
                                    selectedTab = 0
                                    onChangeSheetAnchor(PartnerSheetAnchor.EXPANDED)
                                },
                            ) {
                                Text("История и маршруты", fontSize = 13.sp)
                            }
                            TextButton(
                                onClick = {
                                    selectedTab = 1
                                    onChangeSheetAnchor(PartnerSheetAnchor.EXPANDED)
                                },
                            ) {
                                Text("Для двоих", fontSize = 13.sp)
                            }
                        }
                    }

                    // EXPANDED: 2 clean tabs ("История" | "Для двоих")
                    if (sheetAnchor == PartnerSheetAnchor.EXPANDED) {
                        PrimaryTabRow(selectedTabIndex = selectedTab) {
                            Tab(
                                selected = selectedTab == 0,
                                onClick = { selectedTab = 0 },
                                text = { Text("История") },
                            )
                            Tab(
                                selected = selectedTab == 1,
                                onClick = { selectedTab = 1 },
                                text = { Text("Для двоих") },
                            )
                        }

                        val screenHeightDp = LocalConfiguration.current.screenHeightDp
                        val expandedMaxHeight = remember(screenHeightDp) {
                            (screenHeightDp * 0.48f).dp.coerceIn(220.dp, 420.dp)
                        }
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = expandedMaxHeight)
                                .nestedScroll(sheetNestedScroll)
                                .verticalScroll(activeScrollState),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Spacer(modifier = Modifier.height(2.dp))
                            if (selectedTab == 0) {
                                HistoryPanel(
                                    points = state.historyPoints,
                                    filter = state.historyFilter,
                                    windowHours = state.historyWindowHours,
                                    replayProgress = state.historyReplayProgress,
                                    onSelectFilter = onSelectHistoryFilter,
                                    onSelectWindowHours = onSelectHistoryWindowHours,
                                    onChangeReplayProgress = onChangeHistoryReplay,
                                    onWipeHistory = onWipeHistory,
                                    summary = state.historySummary,
                                    retentionHours = state.settings.appSettings.historyRetentionHours,
                                    showRoutesOnMap = showRoutesOnMap,
                                    onToggleRoutesOnMap = onToggleRoutesOnMap,
                                    movementHistoryEnabled = state.settings.appSettings.movementHistoryEnabled,
                                    isInvisiblePaused = state.settings.appSettings.isInvisiblePaused,
                                    onEnableHistoryRecording = onEnableHistoryRecording,
                                    onOpenRetentionSettings = onOpenSettings,
                                    onUpdateRetentionHours = onUpdateHistoryRetentionHours,
                                    externalIsPlaying = if (useExternalReplayControls) state.historyReplayPlaying else null,
                                    externalPlaybackSpeed = if (useExternalReplayControls) state.historyReplaySpeed else null,
                                    externalReplaySnapshot = if (useExternalReplayControls) state.historyPlaybackSnapshot else null,
                                    onToggleExternalPlayPause = if (useExternalReplayControls) onToggleHistoryReplayPlay else null,
                                    onCycleExternalSpeed = if (useExternalReplayControls) onCycleHistoryReplaySpeed else null,
                                )
                            } else {
                                // Tab "Для двоих": Mood, Shared Places, Navigator, Recent Pulses
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    OutlinedButton(
                                        onClick = onOpenMoodDialog,
                                        modifier = Modifier.weight(1f),
                                    ) {
                                        Icon(Icons.Outlined.Mood, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(modifier = Modifier.width(4.dp))
                                        Text("Настроение", maxLines = 1, fontSize = 12.sp)
                                    }
                                    OutlinedButton(
                                        onClick = onOpenPlacesDialog,
                                        modifier = Modifier.weight(1f),
                                    ) {
                                        Icon(Icons.Outlined.Place, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(modifier = Modifier.width(4.dp))
                                        Text("Места (${state.sharedPlaces.size})", maxLines = 1, fontSize = 12.sp)
                                    }
                                }

                                if (partner?.lat != null && partner.lng != null && !partner.isPaused) {
                                    OutlinedButton(
                                        onClick = { showNavPrivacyConfirm = true },
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Icon(Icons.Outlined.Directions, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Text("Открыть в навигаторе", fontSize = 13.sp)
                                    }
                                }

                                // FEAT-03: Mini feed of recent pulses (in-memory only, wiped on exit/reset)
                                if (state.recentPulses.isNotEmpty()) {
                                    val timeFmt = remember { SimpleDateFormat("HH:mm", Locale.getDefault()) }
                                    Text(
                                        text = "Недавние знаки внимания",
                                        style = MaterialTheme.typography.labelLarge,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    state.recentPulses.take(6).forEach { entry ->
                                        val dir = if (entry.fromPartner) "От партнёра" else "От вас"
                                        val emojiText = when (entry.pulseType) {
                                            PulseType.MISS_YOU -> "❤️ Скучаю"
                                            PulseType.WAVE -> "👋 Привет"
                                            PulseType.HUG -> "🫂 Обнимаю"
                                            PulseType.THINKING_OF_YOU -> "✨ Думаю о тебе"
                                            PulseType.GOOD_NIGHT -> "🌙 Спокойной ночи"
                                            PulseType.WHERE_ARE_YOU -> "📍 Как ты?"
                                            PulseType.PING_NOW -> "🔄 Пинг"
                                        }
                                        Surface(
                                            shape = RoundedCornerShape(12.dp),
                                            color = MaterialTheme.colorScheme.surfaceVariant,
                                            modifier = Modifier.fillMaxWidth(),
                                        ) {
                                            Row(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                                horizontalArrangement = Arrangement.SpaceBetween,
                                                verticalAlignment = Alignment.CenterVertically,
                                            ) {
                                                Text(
                                                    text = "$emojiText · $dir",
                                                    style = MaterialTheme.typography.bodySmall,
                                                )
                                                Text(
                                                    text = timeFmt.format(Date(entry.timestampUtcMs)),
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
            }
        }
    }
}

private fun millisUntilMorning(): Long {
    val nowMs = System.currentTimeMillis()
    val cal = Calendar.getInstance().apply {
        timeInMillis = nowMs
        set(Calendar.HOUR_OF_DAY, 8)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
        if (timeInMillis <= nowMs + 60_000L) {
            add(Calendar.DAY_OF_YEAR, 1)
        }
    }
    return (cal.timeInMillis - nowMs).coerceAtLeast(3_600_000L)
}
