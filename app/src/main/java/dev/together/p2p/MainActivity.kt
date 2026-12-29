package dev.together.p2p

import android.app.ActivityManager
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.together.p2p.diagnostics.DiagnosticComponent
import dev.together.p2p.diagnostics.DiagnosticEventId
import dev.together.p2p.diagnostics.DiagnosticLevel
import dev.together.p2p.diagnostics.DiagnosticResult
import dev.together.p2p.ui.AppDestination
import dev.together.p2p.ui.MainViewModel
import dev.together.p2p.ui.navigation.AppNavHost
import dev.together.p2p.ui.theme.TogetherTheme

class MainActivity : FragmentActivity() {

    private val viewModel: MainViewModel by viewModels()
    private var unlocked by mutableStateOf(false)
    private var promptActive = false
    private var pendingDeepLinkUri: String? = null
    private var lockDeviceMissingSecurity by mutableStateOf(false)
    private var startedDispatchForForeground = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        applyTaskDescription()

        val lockRequired = viewModel.state.value.settings.appSettings.appLockEnabled
        unlocked = if (savedInstanceState != null) {
            savedInstanceState.getBoolean(KEY_UNLOCKED, !lockRequired)
        } else {
            !lockRequired
        }
        lockDeviceMissingSecurity = lockRequired && !canAuthenticateDevice()
        pendingDeepLinkUri = intent?.dataString
        if (unlocked || !lockRequired) {
            consumePendingDeepLink()
        }

        setContent {
            val uiState by viewModel.state.collectAsStateWithLifecycle()
            val vaultError by TogetherApp.from(this).container.prefsStore.vaultErrorFlow.collectAsStateWithLifecycle()
            val lockEnabled = uiState.settings.appSettings.appLockEnabled
            val screenSecure = lockEnabled ||
                uiState.settings.appSettings.screenCaptureProtected ||
                uiState.destination == AppDestination.PAIRING ||
                uiState.destination == AppDestination.DIAGNOSTIC
            val isUnlockedNow = unlocked || !lockEnabled
            LaunchedEffect(screenSecure) {
                if (screenSecure) {
                    window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                } else {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
                }
            }
            LaunchedEffect(isUnlockedNow) {
                TogetherApp.from(this@MainActivity).container.isUiInForeground = isUnlockedNow
                if (isUnlockedNow && !startedDispatchForForeground) {
                    startedDispatchForForeground = true
                    consumePendingDeepLink()
                    viewModel.onActivityStarted()
                }
            }
            TogetherTheme(
                darkTheme = isSystemInDarkTheme(),
                themeMode = uiState.settings.appSettings.themeMode,
            ) {
                Surface(modifier = Modifier.fillMaxSize()) {
                    if (isUnlockedNow) {
                        var vaultErrorDismissed by remember(vaultError) { mutableStateOf(false) }
                        if (vaultError != null && !vaultErrorDismissed) {
                            androidx.compose.material3.AlertDialog(
                                onDismissRequest = { vaultErrorDismissed = true },
                                title = { Text("Ошибка защищённого хранилища") },
                                text = { Text(vaultError.orEmpty()) },
                                confirmButton = {
                                    androidx.compose.material3.TextButton(
                                        onClick = {
                                            if (!viewModel.retryVaultUnlock()) {
                                                vaultErrorDismissed = true
                                            }
                                        },
                                    ) {
                                        Text("Повторить")
                                    }
                                },
                                dismissButton = {
                                    androidx.compose.material3.TextButton(
                                        onClick = { vaultErrorDismissed = true },
                                    ) {
                                        Text("Закрыть")
                                    }
                                },
                            )
                        }
                        AppNavHost(viewModel = viewModel, state = uiState)
                    } else {
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(24.dp),
                            verticalArrangement = Arrangement.Center,
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Text("Приложение заблокировано", style = MaterialTheme.typography.titleMedium)
                            if (lockDeviceMissingSecurity) {
                                Text(
                                    text = "На устройстве не настроен PIN-код или биометрия. Настройте защиту экрана в параметрах Android, чтобы открыть приложение.",
                                    style = MaterialTheme.typography.bodySmall,
                                    textAlign = TextAlign.Center,
                                    modifier = Modifier.padding(top = 12.dp),
                                )
                                OutlinedButton(
                                    onClick = {
                                        runCatching {
                                            startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS))
                                        }
                                    },
                                    modifier = Modifier.padding(top = 16.dp),
                                ) {
                                    Text("Открыть настройки безопасности")
                                }
                            }
                            Button(
                                onClick = { promptUnlock() },
                                modifier = Modifier.padding(top = 16.dp),
                            ) {
                                Text("Разблокировать")
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean(KEY_UNLOCKED, unlocked)
        super.onSaveInstanceState(outState)
    }

    private fun consumePendingDeepLink() {
        val raw = pendingDeepLinkUri ?: return
        pendingDeepLinkUri = null
        intent?.data = null
        viewModel.handleIncomingPairingUri(raw)
    }

    override fun onStart() {
        super.onStart()
        val logger = TogetherApp.from(this).container.diagnosticLogger
        val lockRequired = viewModel.state.value.settings.appSettings.appLockEnabled
        TogetherApp.from(this).container.isUiInForeground = !lockRequired || unlocked
        logger.updateStates(appState = "FOREGROUND")
        logger.record(
            level = DiagnosticLevel.INFO,
            component = DiagnosticComponent.APP,
            eventId = DiagnosticEventId.ANDROID_LIFECYCLE_CHANGED,
            operation = "ON_START",
            result = DiagnosticResult.STATE,
        )
        lockDeviceMissingSecurity = lockRequired && !canAuthenticateDevice()
        if (!lockRequired || unlocked) {
            consumePendingDeepLink()
            if (!startedDispatchForForeground) {
                startedDispatchForForeground = true
                viewModel.onActivityStarted()
            }
        } else if (canAuthenticateDevice() && !promptActive) {
            promptUnlock()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        pendingDeepLinkUri = intent.dataString
        if (unlocked || !viewModel.state.value.settings.appSettings.appLockEnabled) {
            consumePendingDeepLink()
        }
    }

    override fun onResume() {
        super.onResume()
        val lockRequired = viewModel.state.value.settings.appSettings.appLockEnabled
        lockDeviceMissingSecurity = lockRequired && !canAuthenticateDevice()
        if ((!lockRequired || unlocked) && startedDispatchForForeground) {
            viewModel.refreshPermissions()
        }
    }

    override fun onStop() {
        if (!isChangingConfigurations) {
            startedDispatchForForeground = false
            val container = TogetherApp.from(this).container
            container.isUiInForeground = false
            container.diagnosticLogger.updateStates(appState = "BACKGROUND")
            container.diagnosticLogger.record(
                level = DiagnosticLevel.INFO,
                component = DiagnosticComponent.APP,
                eventId = DiagnosticEventId.ANDROID_LIFECYCLE_CHANGED,
                operation = "ON_STOP",
                result = DiagnosticResult.STATE,
            )
            viewModel.onActivityStopped()
            if (viewModel.state.value.settings.appSettings.appLockEnabled) {
                unlocked = false
            }
        }
        super.onStop()
    }

    override fun onDestroy() {
        if (isFinishing) {
            val container = TogetherApp.from(this).container
            container.diagnosticLogger.record(
                level = DiagnosticLevel.INFO,
                component = DiagnosticComponent.APP,
                eventId = DiagnosticEventId.APP_TERMINATED,
                operation = "ON_DESTROY_FINISHING",
                result = DiagnosticResult.STATE,
            )
        }
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    private fun applyTaskDescription() {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val desc = ActivityManager.TaskDescription.Builder()
                    .setLabel(getString(R.string.app_name))
                    .setIcon(R.mipmap.ic_launcher)
                    .build()
                setTaskDescription(desc)
            } else {
                val bmp = BitmapFactory.decodeResource(resources, R.mipmap.ic_launcher)
                setTaskDescription(ActivityManager.TaskDescription(getString(R.string.app_name), bmp))
            }
        }
    }

    private fun canAuthenticateDevice(): Boolean {
        val manager = BiometricManager.from(this)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val authenticators = BiometricManager.Authenticators.BIOMETRIC_WEAK or
                BiometricManager.Authenticators.DEVICE_CREDENTIAL
            return manager.canAuthenticate(authenticators) == BiometricManager.BIOMETRIC_SUCCESS
        }
        val biometricReady = manager.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_WEAK) ==
            BiometricManager.BIOMETRIC_SUCCESS
        val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        val deviceCredentialReady = km?.isDeviceSecure == true
        return biometricReady || deviceCredentialReady
    }

    private fun promptUnlock() {
        if (promptActive) return
        if (!canAuthenticateDevice()) {
            lockDeviceMissingSecurity = true
            return
        }
        lockDeviceMissingSecurity = false
        promptActive = true
        val prompt = BiometricPrompt(
            this,
            ContextCompat.getMainExecutor(this),
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    promptActive = false
                    unlocked = true
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    promptActive = false
                }

                override fun onAuthenticationFailed() {
                    // Keep prompt open until user succeeds or cancels
                }
            },
        )
        val infoBuilder = BiometricPrompt.PromptInfo.Builder()
            .setTitle("Вход в Together P2P")
            .setSubtitle("Подтвердите личность для доступа к карте и ключам")

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            infoBuilder.setAllowedAuthenticators(
                BiometricManager.Authenticators.BIOMETRIC_WEAK or BiometricManager.Authenticators.DEVICE_CREDENTIAL
            )
        } else {
            @Suppress("DEPRECATION")
            infoBuilder.setDeviceCredentialAllowed(true)
        }

        runCatching {
            prompt.authenticate(infoBuilder.build())
        }.onFailure {
            promptActive = false
        }
    }

    private companion object {
        const val KEY_UNLOCKED = "app_unlocked"
    }
}
