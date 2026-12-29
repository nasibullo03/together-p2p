package dev.together.p2p.permissions

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.net.Uri
import android.os.Build
import android.provider.Settings

data class OemAutostartGuide(
    val manufacturerLabel: String,
    val stepsText: String,
    val candidateIntents: List<Intent>,
)

object OemAutostartNavigator {

    fun batterySettingsIntent(): Intent =
        Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    fun appDetailsIntent(packageName: String): Intent =
        Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", packageName, null),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    fun buildAutostartGuide(manufacturer: String = Build.MANUFACTURER): OemAutostartGuide {
        val upper = manufacturer.uppercase()
        return when {
            upper.contains("HUAWEI") || upper.contains("HONOR") -> OemAutostartGuide(
                manufacturerLabel = "Huawei / Honor",
                stepsText = "Настройки → Батарея → Запуск приложений → переключите Together P2P на «Управление вручную» (разрешите Автозапуск, Косвенный запуск и Работа в фоне).",
                candidateIntents = listOf(
                    componentIntent("com.hihonor.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"),
                    componentIntent("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"),
                    componentIntent("com.huawei.systemmanager", "com.huawei.systemmanager.optimize.process.ProtectActivity"),
                ),
            )
            upper.contains("OPPO") || upper.contains("REALME") || upper.contains("ONEPLUS") -> OemAutostartGuide(
                manufacturerLabel = "OPPO / Realme / OnePlus",
                stepsText = "Настройки → Управление приложениями → Together P2P → Использование батареи → «Разрешить работу в фоне» и «Разрешить автозапуск».",
                candidateIntents = listOf(
                    componentIntent("com.oplus.battery", "com.oplus.powermanager.fuelgaue.PowerControlActivity"),
                    componentIntent("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity"),
                    componentIntent("com.oplus.safecenter", "com.oplus.safecenter.permission.startup.StartupAppListActivity"),
                    componentIntent("com.coloros.oppoguardelf", "com.coloros.powermanager.fuelgaue.PowerUsageModelActivity"),
                ),
            )
            upper.contains("INFINIX") || upper.contains("TECNO") || upper.contains("ITEL") || upper.contains("TRANSSION") -> OemAutostartGuide(
                manufacturerLabel = "Infinix / Tecno (XOS / HiOS)",
                stepsText = "1. Откройте Phone Master → Управление приложениями → Автозапуск и включите Together P2P.\n" +
                    "2. В Настройки → Батарея → Экономия заряда приложений выберите «Не ограничивать».",
                candidateIntents = listOf(
                    componentIntent("com.transsion.phonemaster", "com.cyin.himgr.autostart.AutoStartActivity"),
                    componentIntent("com.transsion.phonemaster", "com.transsion.phonemaster.AutoStartManagementActivity"),
                    componentIntent("com.mediatek.duraspeed", "com.mediatek.duraspeed.MainActivity"),
                    componentIntent("com.transsion.batterylab", "com.transsion.batterylab.BatteryActivity"),
                ),
            )
            upper.contains("XIAOMI") || upper.contains("REDMI") || upper.contains("POCO") -> OemAutostartGuide(
                manufacturerLabel = "Xiaomi / Redmi / POCO (MIUI / HyperOS)",
                stepsText = "1. Откройте Безопасность → Разрешения → Автозапуск и включите Together P2P.\n" +
                    "2. В настройках приложения выберите Контроль активности → «Нет ограничений».",
                candidateIntents = listOf(
                    componentIntent("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"),
                    componentIntent("com.miui.powerkeeper", "com.miui.powerkeeper.ui.hiddenappsconfig.HiddenAppsContainerManagementActivity"),
                ),
            )
            upper.contains("SAMSUNG") -> OemAutostartGuide(
                manufacturerLabel = "Samsung (OneUI)",
                stepsText = "1. Настройки → Приложения → Together P2P → Батарея → «Неограниченно».\n" +
                    "2. Добавьте приложение в «Непереводимые в режим сна».",
                candidateIntents = listOf(
                    componentIntent("com.samsung.android.lool", "com.samsung.android.sm.battery.ui.BatteryActivity"),
                ),
            )
            else -> OemAutostartGuide(
                manufacturerLabel = manufacturer,
                stepsText = "Откройте Настройки → Батарея / Оптимизация батареи и выберите «Без ограничений» для Together P2P.",
                candidateIntents = emptyList(),
            )
        }
    }

    fun launchBestSettingsScreen(context: Context): Boolean {
        val guide = buildAutostartGuide()
        val verifiedCandidates = guide.candidateIntents.filter { intent ->
            val pkg = intent.component?.packageName ?: return@filter true
            isSystemPackage(context, pkg)
        }
        for (candidate in verifiedCandidates + listOf(appDetailsIntent(context.packageName), batterySettingsIntent())) {
            val launched = runCatching {
                context.startActivity(candidate)
                true
            }.getOrDefault(false)
            if (launched) return true
        }
        return false
    }

    private fun isSystemPackage(context: Context, pkg: String): Boolean =
        runCatching {
            val info = context.packageManager.getApplicationInfo(pkg, 0)
            (info.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0
        }.getOrDefault(false)

    private fun componentIntent(pkg: String, cls: String): Intent =
        Intent().setComponent(ComponentName(pkg, cls)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
}
