package dev.together.p2p.permissions

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action == Intent.ACTION_BOOT_COMPLETED ||
            action == Intent.ACTION_MY_PACKAGE_REPLACED ||
            action == "android.intent.action.QUICKBOOT_POWERON" ||
            action == "com.htc.intent.action.QUICKBOOT_POWERON"
        ) {
            val request = OneTimeWorkRequestBuilder<BootRestoreWorker>().build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                "together_boot_restore",
                ExistingWorkPolicy.REPLACE,
                request,
            )
        }
    }
}
