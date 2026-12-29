package dev.together.p2p.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.dp
import dev.together.p2p.BuildConfig
import dev.together.p2p.diagnostics.DiagnosticComponent
import dev.together.p2p.diagnostics.DiagnosticEventId
import dev.together.p2p.diagnostics.DiagnosticExportPreview
import dev.together.p2p.diagnostics.DiagnosticUiErrorEntry
import dev.together.p2p.diagnostics.DiagnosticUiSnapshot
import dev.together.p2p.location.RomanticDaySummary
import dev.together.p2p.map.HistoryOwnerFilter
import dev.together.p2p.permissions.PermissionStatus
import dev.together.p2p.storage.AppSettings
import dev.together.p2p.storage.HistoryOwner
import dev.together.p2p.storage.MovementPointEntity
import dev.together.p2p.storage.PartnerStateEntity
import dev.together.p2p.storage.StoredBridgeMode
import dev.together.p2p.tor.TorStatus
import dev.together.p2p.ui.screens.DiagnosticScreen
import dev.together.p2p.ui.screens.MapTopHeaderAndBanners
import dev.together.p2p.ui.screens.PartnerBottomSheet
import dev.together.p2p.ui.screens.PartnerSheetAnchor
import dev.together.p2p.ui.screens.SettingsScreen
import dev.together.p2p.ui.screens.TorStatusDialog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h780dp-xhdpi")
class UxComponentsComposeUiTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun topBarSettingsButtonStaysVisibleAndClickableOn360dpAndPriorityQueueShowsOneSystemBanner() {
        var settingsClicks = 0
        var torDialogClicks = 0
        val state = AppUiState(
            pairingStep = PairingStep.PAIRED,
            torStatus = TorStatus.CONNECTED_DIRECT,
            torSocksPort = null, // Waiting for Tor port triggers banner #1
            peerConnected = true,
            presenceOnline = true,
            presenceRttMs = 158L,
            pingStatusBanner = "Должен быть скрыт под более приоритетным баннером Tor",
            permissions = PermissionStatus(true, true, true, false, true, true),
        )
        composeRule.setContent {
            MaterialTheme {
                MapTopHeaderAndBanners(
                    state = state,
                    onSelectMapProvider = {},
                    onToggleTilesOverTor = {},
                    onRotateTorExit = {},
                    onDismissTorBlockedBanner = {},
                    onOpenSettings = { settingsClicks++ },
                    onOpenTorDialog = { torDialogClicks++ },
                    onDismissPingBanner = {},
                    onDismissLoveBanner = {},
                    onSendPulse = {},
                )
            }
        }

        val settingsNode = composeRule.onNodeWithContentDescription("Настройки")
        settingsNode.assertIsDisplayed()
        val bounds = settingsNode.getBoundsInRoot()
        assertTrue(
            "Expected Settings button pinned flush right on 360dp width, got right=${bounds.right}",
            bounds.right >= 325.dp && bounds.right <= 360.dp,
        )
        composeRule.onNodeWithContentDescription("Выбор карты").assertIsDisplayed()
        settingsNode.performClick()
        assertEquals(1, settingsClicks)

        // Priority banner rule: shows only one system banner
        composeRule.onNodeWithText("Карта ждёт Tor-канала").assertIsDisplayed()
        composeRule.onNodeWithText("Должен быть скрыт под более приоритетным баннером Tor").assertDoesNotExist()

        composeRule.onNodeWithText("Защищено · 158 мс").performClick()
        assertEquals(1, torDialogClicks)
    }

    @Test
    fun torStatusDialogDisplays3StepPipeline() {
        val state = AppUiState(
            torStatus = TorStatus.CONNECTED_DIRECT,
            peerConnected = true,
            sessionFingerprint = "AA11-BB22",
            presenceOnline = true,
            presenceRttMs = 110L,
        )
        composeRule.setContent {
            MaterialTheme {
                TorStatusDialog(
                    state = state,
                    onProbePresence = {},
                    onRotateTorExit = {},
                    onDismiss = {},
                )
            }
        }
        composeRule.onNodeWithText("1. Сеть Tor").assertIsDisplayed()
        composeRule.onNodeWithText("2. Связь с партнёром").assertIsDisplayed()
        composeRule.onNodeWithText("3. Шифрование Noise").assertIsDisplayed()
    }

    @Test
    fun partnerBottomSheetSwipeTransitionsHalfToExpandedTabsAndInlineRetentionPickerWorks() {
        var retentionHours by mutableIntStateOf(168)
        var anchor by mutableStateOf(PartnerSheetAnchor.HALF)
        val t0 = 1_700_000_000_000L
        val pts = listOf(
            MovementPointEntity(1, HistoryOwner.SELF, 1, 40.28, 69.62, 5f, timestampUtcMs = t0, receivedAtUtcMs = t0),
            MovementPointEntity(2, HistoryOwner.PARTNER, 1, 40.281, 69.621, 5f, timestampUtcMs = t0 + 60_000L, receivedAtUtcMs = t0),
            MovementPointEntity(3, HistoryOwner.SELF, 2, 40.282, 69.622, 5f, timestampUtcMs = t0 + 120_000L, receivedAtUtcMs = t0),
        )
        val basePartner = PartnerStateEntity(
            displayName = "Аня",
            lat = 40.281,
            lng = 69.621,
            accuracyMeters = 8f,
            batteryPct = 82,
            isCharging = false,
            isPaused = false,
            lastSeenUtcMs = System.currentTimeMillis(),
            avatarSha256 = null,
            avatarPath = null,
        )

        composeRule.setContent {
            MaterialTheme {
                PartnerBottomSheet(
                    state = AppUiState(
                        pairingStep = PairingStep.PAIRED,
                        partnerState = basePartner,
                        settings = UiSettingsModel(appSettings = AppSettings(historyRetentionHours = retentionHours)),
                        historyPoints = pts,
                        historySummary = RomanticDaySummary(45, 1200.0, 800.0),
                        historyWindowHours = 720,
                        historyFilter = HistoryOwnerFilter.BOTH,
                    ),
                    sheetAnchor = anchor,
                    onChangeSheetAnchor = { anchor = it },
                    partnerBitmap = null,
                    showRoutesOnMap = false,
                    onToggleRoutesOnMap = {},
                    onPingPartner = {},
                    onSendPulse = {},
                    onSelectTrackingMode = { _, _ -> },
                    onSelectHistoryFilter = {},
                    onSelectHistoryWindowHours = {},
                    onChangeHistoryReplay = {},
                    onWipeHistory = {},
                    onEnableHistoryRecording = {},
                    onOpenSettings = {},
                    onOpenPairing = {},
                    onOpenMoodDialog = {},
                    onOpenPlacesDialog = {},
                    onUpdateHistoryRetentionHours = { retentionHours = it },
                )
            }
        }

        // Swipe up starting directly from "Скучаю" button expands HALF -> EXPANDED
        composeRule.onNodeWithText("Скучаю").performTouchInput {
            swipeUp(startY = bottom, endY = top - 160f)
        }
        composeRule.waitForIdle()
        assertEquals(PartnerSheetAnchor.EXPANDED, anchor)

        // Switch to "Для двоих" tab and back to "История"
        composeRule.onNodeWithText("Для двоих").performClick()
        composeRule.onNodeWithText("Места (0)").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("История").performClick()

        // Inline retention picker opens right over map without leaving History
        composeRule.onNodeWithText("Маршрут за 30 дн").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("3 точки").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("Линии маршрута на карте").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("Изменить срок").performScrollTo().performClick()
        composeRule.onNodeWithText("30 дней").performClick()
        assertEquals(720, retentionHours)

        // Swipe down starting on non-scrolling controls ("Скучаю") collapses EXPANDED -> HALF
        composeRule.onNodeWithText("Скучаю").performTouchInput {
            swipeDown(startY = top, endY = bottom + 180f)
        }
        composeRule.waitForIdle()
        assertTrue("Expected sheet to collapse on downward swipe from controls, was $anchor", anchor != PartnerSheetAnchor.EXPANDED)
    }

    @Test
    fun settingsScreenPromptsOnInvalidBridgeBackAndOpensLogPreviewBeforeShare() {
        var showSettings by mutableStateOf(true)
        var savedSettings = AppSettings(bridgeMode = StoredBridgeMode.CUSTOM_OBFS4)
        var currentState by mutableStateOf(
            AppUiState(
                settings = UiSettingsModel(appSettings = savedSettings),
            )
        )

        composeRule.setContent {
            MaterialTheme {
                if (showSettings) {
                    SettingsScreen(
                        state = currentState,
                        onBack = { showSettings = false },
                        onSelectMapProvider = {},
                        onUpdateSettings = { transform ->
                            savedSettings = transform(savedSettings)
                            currentState = currentState.copy(settings = currentState.settings.copy(appSettings = savedSettings))
                        },
                        onNavigate = {},
                        onCheckUpdates = {},
                        onDownloadUpdate = {},
                        onCancelDownload = {},
                        onInstallReadyUpdate = {},
                        onOpenInstallSettings = {},
                        onWipeHistory = {},
                        onWipeAllData = {},
                        onPrepareDiagnosticPreview = { cb ->
                            cb(DiagnosticExportPreview(files = emptyList(), totalBytes = 128L, privacyCheckPassed = true, redactionAppliedCount = 0))
                        },
                    )
                }
            }
        }

        composeRule.onNodeWithText("Встроенный Tor: ${BuildConfig.TOR_ANDROID_VERSION}").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("Поделиться логами").performScrollTo().performClick()
        composeRule.onNodeWithText("Поделиться отчётом (ZIP)").assertIsDisplayed()
        composeRule.onNodeWithText("Отмена").performClick()

        // Invalid bridge triggers confirm dialog on Back and must not overwrite saved bridges
        composeRule.onNodeWithText("Строки мостов (obfs4 / snowflake / webtunnel)")
            .performScrollTo()
            .performTextInput("invalid-bridge-format")
        composeRule.onNodeWithContentDescription("Назад").performClick()
        composeRule.onNodeWithText("Неверный формат параметров").assertIsDisplayed()
        composeRule.onNodeWithText("Отменить и выйти").performClick()
        composeRule.waitForIdle()
        assertFalse(showSettings)
        assertFalse(savedSettings.customBridgeLines.contains("invalid-bridge-format"))
    }

    @Test
    fun diagnosticScreenExpandsFullCrashTraceOnTap() {
        val longTrace = "IllegalStateException(Boom) @ " + "Screen.method:10 <- ".repeat(15) + "TAIL_MARKER_FRAME"
        val snapshot = DiagnosticUiSnapshot(
            loggingEnabled = true,
            sessionId = "1a2b3c4d",
            torState = "CONNECTED_DIRECT",
            recentErrors = listOf(
                DiagnosticUiErrorEntry(
                    timestampUtcMs = 1_700_000_000_000L,
                    component = DiagnosticComponent.APP,
                    eventId = DiagnosticEventId.UNCAUGHT_EXCEPTION,
                    errorCode = "IllegalStateException",
                    safeMessage = longTrace,
                ),
            ),
        )
        composeRule.setContent {
            MaterialTheme {
                DiagnosticScreen(
                    snapshot = snapshot,
                    onBack = {},
                    onToggleLogging = {},
                    onPrepareExportPreview = {},
                    onConfirmExportZip = {},
                    onClearLogs = {},
                )
            }
        }

        composeRule.onNodeWithText(BuildConfig.TOR_ANDROID_VERSION).assertIsDisplayed()
        composeRule.onNodeWithText("Подключён (прямой)").assertIsDisplayed()
        composeRule.onNodeWithText("Последние ошибки и сбои (1)").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("Полный стек").performScrollTo().performClick()
        composeRule.onNodeWithText("Свернуть").performScrollTo().assertIsDisplayed()
    }
}
