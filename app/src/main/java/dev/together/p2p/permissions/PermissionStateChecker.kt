package dev.together.p2p.permissions

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat

object PermissionStateChecker {

    fun check(context: Context): PermissionStatus {
        val fine = hasPermission(context, Manifest.permission.ACCESS_FINE_LOCATION)
        val coarse = hasPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION)
        val background = hasPermission(context, Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        val appNotificationsEnabled = runCatching {
            NotificationManagerCompat.from(context).areNotificationsEnabled()
        }.getOrDefault(true)
        val notifications = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            hasPermission(context, Manifest.permission.POST_NOTIFICATIONS) && appNotificationsEnabled
        } else {
            appNotificationsEnabled
        }
        val activity = false
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val batteryIgnored = pm?.isIgnoringBatteryOptimizations(context.packageName) ?: false

        return PermissionStatus(
            fineLocation = fine,
            coarseLocation = coarse,
            backgroundLocation = background,
            notifications = notifications,
            activityRecognition = activity,
            batteryOptimizationIgnored = batteryIgnored,
        )
    }

    private fun hasPermission(context: Context, permission: String): Boolean =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
}
