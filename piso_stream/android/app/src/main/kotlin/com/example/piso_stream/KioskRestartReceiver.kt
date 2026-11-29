package com.example.piso_stream

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.UserManager
import android.util.Log
import java.util.concurrent.Executors

class KioskRestartReceiver : BroadcastReceiver() {
    private val logTag = "PisoStreamKiosk"

    companion object {
        const val ACTION_RESTORE_SUSPENDED_PACKAGES =
            "com.example.piso_stream.RESTORE_SUSPENDED_PACKAGES"
        private val recoveryExecutor = Executors.newSingleThreadExecutor()
    }

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action == ACTION_RESTORE_SUSPENDED_PACKAGES) {
            if (context.getSystemService(UserManager::class.java)?.isUserUnlocked != true) {
                Log.i(logTag, "PACKAGE_RESTORE_ALARM_DEFERRED userUnlocked=false")
                return
            }
            val manager = context.getSystemService(android.app.admin.DevicePolicyManager::class.java)
            if (manager?.isDeviceOwnerApp(context.packageName) != true) {
                Log.e(logTag, "PACKAGE_RESTORE_ALARM_SKIPPED deviceOwner=false")
                return
            }
            Log.i(logTag, "PACKAGE_RESTORE_ALARM_RECEIVED")
            restorePackagesAsync(context, manager)
            return
        }
        if (
            action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED &&
            action != Intent.ACTION_LOCKED_BOOT_COMPLETED &&
            action != Intent.ACTION_USER_UNLOCKED
        ) {
            return
        }

        val userManager = context.getSystemService(UserManager::class.java)
        if (userManager?.isUserUnlocked != true) {
            Log.d(logTag, "Deferring launcher startup until ACTION_USER_UNLOCKED. action=$action")
            return
        }

        Log.d(logTag, "Starting launcher after user unlock. action=$action")
        val devicePolicyManager =
            context.getSystemService(android.app.admin.DevicePolicyManager::class.java)
        if (devicePolicyManager?.isDeviceOwnerApp(context.packageName) == true) {
            restorePackagesAsync(context, devicePolicyManager)
        }

        val launchIntent = context.packageManager.getLaunchIntentForPackage(context.packageName)
            ?.apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP
                )
            }
            ?: return

        val pendingIntent = PendingIntent.getActivity(
            context,
            2001,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val alarmManager = context.getSystemService(AlarmManager::class.java) ?: return
        val triggerAt = System.currentTimeMillis() + 3000

        ChargingMonitorReceiver.scheduleNext(context, 5000L)
        ChargingMonitorService.start(context)

        alarmManager.setExactAndAllowWhileIdle(
            AlarmManager.RTC_WAKEUP,
            triggerAt,
            pendingIntent
        )
    }

    private fun restorePackagesAsync(
        context: Context,
        manager: android.app.admin.DevicePolicyManager
    ) {
        val pending = goAsync()
        recoveryExecutor.execute {
            try {
                SuspendedPackageRecovery.restoreDue(
                    context,
                    manager,
                    android.content.ComponentName(context, KioskDeviceAdminReceiver::class.java),
                    logTag
                )
            } finally {
                pending.finish()
            }
        }
    }
}
