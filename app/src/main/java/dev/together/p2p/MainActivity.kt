package dev.together.p2p

import android.app.ActivityManager
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Bundle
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
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.together.p2p.ui.MainViewModel
import dev.together.p2p.ui.navigation.AppNavHost
import dev.together.p2p.ui.theme.TogetherTheme

class MainActivity : FragmentActivity() {

    private val viewModel: MainViewModel by viewModels()
    private var unlocked by mutableStateOf(false)
    private var promptActive = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        applyTaskDescription()
        viewModel.handleIncomingPairingUri(intent?.dataString)

        val lockRequired = viewModel.state.value.settings.appSettings.appLockEnabled
        unlocked = !lockRequired || !canAuthenticateDevice()

        setContent {
            val uiState by viewModel.state.collectAsStateWithLifecycle()
            val lockEnabled = uiState.settings.appSettings.appLockEnabled
            LaunchedEffect(lockEnabled) {
                if (lockEnabled) {
                    window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                } else {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
                }
            }
            TogetherTheme(
                darkTheme = isSystemInDarkTheme(),
                themeMode = uiState.settings.appSettings.themeMode,
            ) {
                Surface(modifier = Modifier.fillMaxSize()) {
                    if (unlocked || !lockEnabled) {
                        AppNavHost(viewModel = viewModel, state = uiState)
                    } else {
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(24.dp),
                            verticalArrangement = Arrangement.Center,
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Text("Приложение заблокировано")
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

    override fun onStart() {
        super.onStart()
        viewModel.onActivityStarted()
        val lockRequired = viewModel.state.value.settings.appSettings.appLockEnabled
        if (lockRequired && canAuthenticateDevice() && !unlocked && !promptActive) {
            promptUnlock()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        viewModel.handleIncomingPairingUri(intent.dataString)
    }

    override fun onResume() {
        super.onResume()
        viewModel.refreshPermissions()
    }

    override fun onStop() {
        viewModel.onActivityStopped()
        if (viewModel.state.value.settings.appSettings.appLockEnabled) {
            unlocked = false
        }
        super.onStop()
    }

    @Suppress("DEPRECATION")
    private fun applyTaskDescription() {
        runCatching {
            val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                ActivityManager.TaskDescription.Builder()
                    .setLabel(getString(R.string.app_name))
            } else {
                ActivityManager.TaskDescription.Builder()
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                builder.setIcon(R.mipmap.ic_launcher)
            } else {
                val bmp = BitmapFactory.decodeResource(resources, R.mipmap.ic_launcher)
                setTaskDescription(ActivityManager.TaskDescription(getString(R.string.app_name), bmp))
                return
            }
            setTaskDescription(builder.build())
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
            unlocked = true
            return
        }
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

        prompt.authenticate(infoBuilder.build())
    }
}
