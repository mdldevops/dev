package com.example.piso_stream

import android.app.ActivityManager
import android.app.admin.DevicePolicyManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.UserManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import android.util.Log
import java.io.File
import java.util.LinkedHashSet
import java.util.concurrent.Executors

internal object SessionStateSynchronization {
    val lock = Any()
}

internal data class PackageSuspensionResult(
    val suspensionApplied: Boolean,
    val restorationScheduled: Boolean
)

internal object CoinSessionAlarmState {
    const val ACTIVE_SESSION_ID_KEY = "flutter.coin_session_active_id"
    const val ACTIVE_UNTIL_KEY = "flutter.coin_session_active_until_ms"
    const val SUPPRESSED_WARNING_SESSION_ID_KEY = "flutter.coin_session_suppressed_warning_id"
    const val SUPPRESSED_WARNING_EXPIRY_KEY = "flutter.coin_session_suppressed_warning_expiry_ms"

    fun isActiveFor(prefs: SharedPreferences, sessionId: String, nowMs: Long): Boolean =
        prefs.getString(ACTIVE_SESSION_ID_KEY, null) == sessionId &&
            prefs.getLong(ACTIVE_UNTIL_KEY, 0L) > nowMs
}

internal object SuspendedPackageRecovery {
    private const val PREFS_NAME = "kiosk_policy_prefs"
    private const val PACKAGES_KEY = "pending_package_restores"
    private const val RESTORE_AT_PREFIX = "pending_package_restore_at_"
    private val lock = Any()

    private fun alarmPendingIntent(context: Context): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            4207,
            Intent(context, KioskRestartReceiver::class.java).apply {
                action = KioskRestartReceiver.ACTION_RESTORE_SUSPENDED_PACKAGES
                setPackage(context.packageName)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    fun record(context: Context, packageName: String, restoreAtMs: Long): Boolean =
        synchronized(lock) {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val packages = prefs.getStringSet(PACKAGES_KEY, emptySet()).orEmpty().toMutableSet()
            packages.add(packageName)
            val saved = prefs.edit()
                .putStringSet(PACKAGES_KEY, packages)
                .putLong(RESTORE_AT_PREFIX + packageName, restoreAtMs)
                .commit()
            if (saved) scheduleNextLocked(context, prefs)
            saved
        }

    fun clear(context: Context, packageName: String) = synchronized(lock) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val packages = prefs.getStringSet(PACKAGES_KEY, emptySet()).orEmpty().toMutableSet()
        packages.remove(packageName)
        val saved = prefs.edit()
            .putStringSet(PACKAGES_KEY, packages)
            .remove(RESTORE_AT_PREFIX + packageName)
            .commit()
        scheduleNextLocked(context, prefs)
        saved
    }

    fun schedule(
        context: Context,
        manager: DevicePolicyManager,
        admin: ComponentName,
        packageName: String,
        delayMs: Long,
        resetDeadline: Boolean = false
    ) {
        synchronized(lock) {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val packages = prefs.getStringSet(PACKAGES_KEY, emptySet()).orEmpty().toMutableSet()
            packages.add(packageName)
            val restoreAt = prefs.getLong(RESTORE_AT_PREFIX + packageName, 0L)
                .takeIf { !resetDeadline && it > System.currentTimeMillis() }
                ?: (System.currentTimeMillis() + delayMs.coerceAtLeast(0L))
            val saved = prefs.edit()
                .putStringSet(PACKAGES_KEY, packages)
                .putLong(RESTORE_AT_PREFIX + packageName, restoreAt)
                .commit()
            if (saved) scheduleNextLocked(context, prefs)
            Log.i("PisoStreamKiosk", "PACKAGE_RESTORE_ALARM_SCHEDULED package=$packageName atMs=$restoreAt saved=$saved")
        }
    }

    private fun scheduleNextLocked(context: Context, prefs: SharedPreferences) {
        val packages = prefs.getStringSet(PACKAGES_KEY, emptySet()).orEmpty()
        val nextAt = packages
            .map { prefs.getLong(RESTORE_AT_PREFIX + it, 0L) }
            .filter { it > 0L }
            .minOrNull()
        val alarmManager = context.getSystemService(android.app.AlarmManager::class.java)
        if (nextAt == null || alarmManager == null) {
            if (nextAt == null) {
                context.getSystemService(android.app.AlarmManager::class.java)
                    ?.cancel(alarmPendingIntent(context))
            }
            return
        }
        val pendingIntent = alarmPendingIntent(context)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !alarmManager.canScheduleExactAlarms()) {
            alarmManager.setAndAllowWhileIdle(
                android.app.AlarmManager.RTC_WAKEUP,
                nextAt,
                pendingIntent
            )
            Log.w("PisoStreamKiosk", "PACKAGE_RESTORE_ALARM_INEXACT atMs=$nextAt")
        } else {
            alarmManager.setExactAndAllowWhileIdle(
                android.app.AlarmManager.RTC_WAKEUP,
                nextAt,
                pendingIntent
            )
        }
    }

    fun restoreDue(
        context: Context,
        manager: DevicePolicyManager,
        admin: ComponentName,
        logTag: String
    ) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val packages = prefs.getStringSet(PACKAGES_KEY, emptySet()).orEmpty().toList()
        packages.forEach { packageName ->
            val restoreAt = prefs.getLong(RESTORE_AT_PREFIX + packageName, 0L)
            if (restoreAt <= System.currentTimeMillis()) {
                if (!restoreOne(context, manager, admin, packageName)) {
                    Log.w(logTag, "PACKAGE_RESTORE_PENDING package=$packageName retry=scheduled")
                }
            }
        }
        synchronized(lock) {
            scheduleNextLocked(context, context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE))
        }
    }

    private fun restoreOne(
        context: Context,
        manager: DevicePolicyManager,
        admin: ComponentName,
        packageName: String
    ): Boolean = synchronized(lock) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (!prefs.getStringSet(PACKAGES_KEY, emptySet()).orEmpty().contains(packageName)) {
            return@synchronized true
        }
        val restoreAt = prefs.getLong(RESTORE_AT_PREFIX + packageName, 0L)
        val waitMs = restoreAt - System.currentTimeMillis()
        if (waitMs > 0) {
            schedule(context, manager, admin, packageName, waitMs)
            return@synchronized false
        }
        try {
            val failed = manager.setPackagesSuspended(admin, arrayOf(packageName), false)
            if (failed.isEmpty()) {
                clear(context, packageName)
                Log.i("PisoStreamKiosk", "PACKAGE_RESTORE_RESULT package=$packageName restored=true")
                true
            } else {
                Log.e("PisoStreamKiosk", "PACKAGE_RESTORE_RESULT package=$packageName restored=false failures=${failed.joinToString()}")
                schedule(context, manager, admin, packageName, 10_000L)
                false
            }
        } catch (error: Exception) {
            Log.e("PisoStreamKiosk", "PACKAGE_RESTORE_RESULT package=$packageName restored=false", error)
            schedule(context, manager, admin, packageName, 10_000L)
            false
        }
    }
}

class KioskSessionAlarmReceiver : BroadcastReceiver() {
    companion object {
        const val ACTION_WARN_ONE_MINUTE = "com.example.piso_stream.SESSION_WARN_ONE_MINUTE"
        const val ACTION_WARN_TWENTY_SECONDS =
            "com.example.piso_stream.SESSION_WARN_TWENTY_SECONDS"
        const val ACTION_SESSION_EXPIRED = "com.example.piso_stream.SESSION_EXPIRED"
        const val EXTRA_TITLE = "title"
        const val EXTRA_BODY = "body"
        const val EXTRA_SESSION_ID = "session_id"
        const val EXTRA_SESSION_EXPIRY_MS = "session_expiry_ms"
        const val EXTRA_ALARM_ACTION = "alarm_action"
        const val EXPIRED_SESSION_ID_KEY = "flutter.session_expired_session_id"
        const val EXPIRED_SESSION_EXPIRY_KEY = "flutter.session_expired_expiry_ms"
        const val SESSION_ALERT_CHANNEL_ID = "session_alerts"
        const val SESSION_ALERT_NOTIFICATION_ID = 3101
        const val SESSION_EXPIRED_CHANNEL_ID = "session_expired_alerts"
        const val SESSION_EXPIRED_NOTIFICATION_ID = 3106
        const val SESSION_WARN_ONE_MINUTE_REQUEST_CODE = 3102
        const val SESSION_WARN_TWENTY_SECONDS_REQUEST_CODE = 3103
        const val SESSION_EXPIRED_REQUEST_CODE = 3104
        private const val FLUTTER_PREFS_NAME = "FlutterSharedPreferences"
        private const val POLICY_PREFS_NAME = "kiosk_policy_prefs"
        private const val LAST_LAUNCHED_APP_KEY = "last_launched_app_package"
        private val receiverExecutor = Executors.newSingleThreadExecutor()
    }

    private val logTag = "PisoStreamKiosk"

    override fun onReceive(context: Context, intent: Intent) {
        if (context.getSystemService(UserManager::class.java)?.isUserUnlocked != true) {
            Log.d(logTag, "Deferring session alarm action=${intent.action}: user locked")
            return
        }
        val alarmSessionId = intent.getStringExtra(EXTRA_SESSION_ID)
        val prefs = context.getSharedPreferences(FLUTTER_PREFS_NAME, Context.MODE_PRIVATE)
        val alarmExpiry = intent.getLongExtra(EXTRA_SESSION_EXPIRY_MS, -1L)
        val currentAtReceipt = synchronized(SessionStateSynchronization.lock) {
            val activeId = prefs.getString("flutter.session_id", null)
            val activeExpiry = prefs.getLong("flutter.session_expires_at", 0L)
            Triple(activeId, activeExpiry, alarmSessionId == activeId && alarmExpiry > 0L && alarmExpiry == activeExpiry)
        }
        if (alarmSessionId.isNullOrBlank() || !currentAtReceipt.third) {
            Log.w(logTag, "SESSION_ALARM_STALE action=${intent.action} sessionId=$alarmSessionId activeSessionId=${currentAtReceipt.first} alarmExpiry=$alarmExpiry activeExpiry=${currentAtReceipt.second}")
            return
        }
        context.getSystemService(DevicePolicyManager::class.java)?.let { manager ->
            if (manager.isDeviceOwnerApp(context.packageName)) {
                val restorePending = goAsync()
                receiverExecutor.execute {
                    try {
                        SuspendedPackageRecovery.restoreDue(
                            context,
                            manager,
                            ComponentName(context, KioskDeviceAdminReceiver::class.java),
                            logTag
                        )
                    } finally {
                        restorePending.finish()
                    }
                }
            }
        }

        when (intent.getStringExtra(EXTRA_ALARM_ACTION) ?: intent.action) {
            ACTION_WARN_ONE_MINUTE -> {
                showWarningNotification(
                    context = context,
                    title = intent.getStringExtra(EXTRA_TITLE) ?: "Session Time Warning",
                    body = intent.getStringExtra(EXTRA_BODY)
                        ?: "Your session is about to expire."
                )
            }

            ACTION_WARN_TWENTY_SECONDS -> {
                val title = intent.getStringExtra(EXTRA_TITLE) ?: "20 seconds remaining"
                val body = intent.getStringExtra(EXTRA_BODY)
                    ?: "20 seconds remain. Insert coins now if you want to continue your session."
                handleTwentySecondWarning(
                    context,
                    alarmSessionId!!,
                    alarmExpiry,
                    title,
                    body
                )
            }

            ACTION_SESSION_EXPIRED -> {
                val pending = goAsync()
                receiverExecutor.execute {
                    try {
                        handleSessionExpired(context, alarmSessionId!!, alarmExpiry)
                    } finally {
                        pending.finish()
                    }
                }
            }
        }
    }

    private fun handleTwentySecondWarning(
        context: Context,
        sessionId: String,
        expiryMs: Long,
        title: String,
        body: String
    ) {
        val prefs = context.getSharedPreferences(FLUTTER_PREFS_NAME, Context.MODE_PRIVATE)
        val shouldReturn = synchronized(SessionStateSynchronization.lock) {
            val activeId = prefs.getString("flutter.session_id", null)
            val activeExpiry = prefs.getLong("flutter.session_expires_at", 0L)
            if (activeId != sessionId || activeExpiry != expiryMs) {
                Log.i(logTag, "SESSION_WARNING_STALE sessionId=$sessionId activeSessionId=$activeId alarmExpiry=$expiryMs activeExpiry=$activeExpiry")
                return@synchronized false
            }
            if (CoinSessionAlarmState.isActiveFor(prefs, sessionId, System.currentTimeMillis())) {
                val saved = prefs.edit()
                    .putString(CoinSessionAlarmState.SUPPRESSED_WARNING_SESSION_ID_KEY, sessionId)
                    .putLong(CoinSessionAlarmState.SUPPRESSED_WARNING_EXPIRY_KEY, expiryMs)
                    .commit()
                Log.i(logTag, "SESSION_WARNING_SUPPRESSED coinSessionActive=true sessionId=$sessionId expiry=$expiryMs saved=$saved notification=false foreground=false")
                return@synchronized false
            }

            // Serialize notification delivery with coin-page activation so it cannot
            // be emitted after the native active marker has been committed.
            showWarningNotification(context, title, body)
            true
        }
        if (shouldReturn) {
            returnLauncherToFront(context, sessionId, expiryMs)
        }
    }

    private fun handleSessionExpired(context: Context, sessionId: String, alarmExpiry: Long) {
        val prefs = context.getSharedPreferences(FLUTTER_PREFS_NAME, Context.MODE_PRIVATE)
        val claimed = synchronized(SessionStateSynchronization.lock) {
            val latestId = prefs.getString("flutter.session_id", null)
            val latestExpiry = if (prefs.contains("flutter.session_expires_at")) {
                prefs.getLong("flutter.session_expires_at", 0L)
            } else {
                0L
            }
            val now = System.currentTimeMillis()
            if (latestId != sessionId || latestExpiry != alarmExpiry || latestExpiry > now) {
                Log.w(logTag, "SESSION_EXPIRATION_SKIPPED sessionId=$sessionId activeSessionId=$latestId alarmExpiry=$alarmExpiry activeExpiry=$latestExpiry now=$now")
                false
            } else {
                val currentCustomer = prefs.getString(flutterKey("current_customer_username"), null)
                    ?.trim()
                    .orEmpty()
                val currentRole = prefs.getString(flutterKey("current_customer_role"), null)
                    ?.trim()
                    ?.lowercase()
                    .orEmpty()

                val editor = prefs.edit()
                    .remove("flutter.session_id")
                    .remove("flutter.session_expires_at")
                    .putBoolean(flutterKey("session_expired_pending"), true)
                    .putString(EXPIRED_SESSION_ID_KEY, sessionId)
                    .putLong(EXPIRED_SESSION_EXPIRY_KEY, alarmExpiry)

                if (currentCustomer.isNotEmpty() && currentRole != "admin") {
                    editor.putLong(flutterKey("customer_idle_deadline"), now + 60_000L)
                    editor.remove(flutterKey("current_customer_username"))
                    editor.remove(flutterKey("current_customer_role"))
                } else {
                    editor.remove(flutterKey("customer_idle_deadline"))
                }
                if (!editor.commit()) {
                    Log.e(logTag, "SESSION_EXPIRATION_CLAIM_FAILED sessionId=$sessionId expiry=$alarmExpiry")
                    false
                } else {
                    Log.i(logTag, "SESSION_EXPIRATION_CLAIMED sessionId=$sessionId expiry=$alarmExpiry")
                    true
                }
            }
        }
        if (!claimed) {
            return
        }

        cancelSessionAlarms(context, sessionId)

        closeLastLaunchedApp(context)
        val launchIntent = Intent(context, MainActivity::class.java).apply {
            flags =
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
            putExtra(MainActivity.EXTRA_SESSION_EXPIRED, true)
            putExtra(EXTRA_SESSION_ID, sessionId)
            putExtra(EXTRA_SESSION_EXPIRY_MS, alarmExpiry)
            putExtra(MainActivity.EXTRA_FORCE_SCREEN_ON, true)
        }

        try {
            context.startActivity(launchIntent)
            Log.i(logTag, "SESSION_EXPIRATION_LAUNCH_SENT sessionId=$sessionId")
        } catch (error: Exception) {
            Log.e(logTag, "SESSION_EXPIRATION_LAUNCH_FAILED sessionId=$sessionId", error)
        }

        showExpiredNotification(context)
        NotificationManagerCompat.from(context).cancel(SESSION_ALERT_NOTIFICATION_ID)

    }

    private fun cancelSessionAlarms(context: Context, sessionId: String) {
        val alarmManager = context.getSystemService(android.app.AlarmManager::class.java)
            ?: return
        val alarms = listOf(
            ACTION_WARN_ONE_MINUTE to SESSION_WARN_ONE_MINUTE_REQUEST_CODE,
            ACTION_WARN_TWENTY_SECONDS to SESSION_WARN_TWENTY_SECONDS_REQUEST_CODE,
            ACTION_SESSION_EXPIRED to SESSION_EXPIRED_REQUEST_CODE
        )
        alarms.forEach { (action, requestCode) ->
            val alarmIntent = Intent(context, KioskSessionAlarmReceiver::class.java).apply {
                this.action = "$action.$sessionId"
                putExtra(EXTRA_ALARM_ACTION, action)
                putExtra(EXTRA_SESSION_ID, sessionId)
            }
            val pendingIntent = PendingIntent.getBroadcast(
                context,
                requestCode,
                alarmIntent,
                PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
            ) ?: return@forEach
            alarmManager.cancel(pendingIntent)
            pendingIntent.cancel()
        }
        Log.d(logTag, "SESSION_ALARMS_CANCELLED sessionId=$sessionId")
    }

    private fun showExpiredNotification(context: Context) {
        Log.d("KioskSessionAlarmReceiver", "Preparing expired notification")
        val notificationsEnabled = NotificationManagerCompat.from(context).areNotificationsEnabled()
        Log.d("KioskSessionAlarmReceiver", "areNotificationsEnabled=$notificationsEnabled")
        val channelId = createExpiredNotificationChannel(context)
        try {
            val manager = context.getSystemService(NotificationManager::class.java)
            Log.d("KioskSessionAlarmReceiver", "expired channel exists=${manager?.getNotificationChannel(channelId) != null}")
        } catch (_: Exception) {
        }
        val title = "Session expired"
        val body = "Your session has ended and you have been logged out."
        val fullScreenIntent = buildLauncherPendingIntent(context)
        val builder = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .setAutoCancel(true)
            .setOnlyAlertOnce(false)
            .setContentIntent(fullScreenIntent)
            .setFullScreenIntent(fullScreenIntent, true)

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            builder.setSound(resolveNotificationSoundUri(null))
            builder.setVibrate(longArrayOf(0, 300, 200, 300))
        }

        try {
            NotificationManagerCompat.from(context)
                .notify(SESSION_EXPIRED_NOTIFICATION_ID, builder.build())
            Log.d("KioskSessionAlarmReceiver", "expired notification posted")
        } catch (_: SecurityException) {
            Log.w("KioskSessionAlarmReceiver", "SecurityException posting expired notification")
        }
    }

    private fun createExpiredNotificationChannel(context: Context): String {
        val channelId = SESSION_EXPIRED_CHANNEL_ID
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return channelId
        }

        val manager = context.getSystemService(NotificationManager::class.java) ?: return channelId
        val existingChannel = manager.getNotificationChannel(channelId)
        val soundUri = resolveNotificationSoundUri(null)
        if (existingChannel != null) {
            if (existingChannel.importance != NotificationManager.IMPORTANCE_HIGH ||
                existingChannel.shouldVibrate() != true ||
                existingChannel.sound != soundUri
            ) {
                manager.deleteNotificationChannel(channelId)
            } else {
                return channelId
            }
        }

        val channel = NotificationChannel(
            channelId,
            "Session expired alerts",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Notifications for session expiry and logout events."
            enableVibration(true)
            vibrationPattern = longArrayOf(0, 300, 200, 300)
            setSound(
                soundUri,
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
            )
        }

        manager.createNotificationChannel(channel)
        return channelId
    }

    private fun showWarningNotification(context: Context, title: String, body: String) {
        Log.d("KioskSessionAlarmReceiver", "Preparing warning notification: $title")
        val prefs = context.getSharedPreferences(FLUTTER_PREFS_NAME, Context.MODE_PRIVATE)
        val enabled = prefs.getBoolean(flutterKey("low_time_alerts_enabled"), true)
        if (!enabled) {
            return
        }

        val soundPath = prefs.getString(flutterKey("low_time_alerts_sound_path"), null)
            ?.trim()
            .orEmpty()
        val vibrationEnabled = prefs.getBoolean(
            flutterKey("low_time_alerts_vibration_enabled"),
            true
        )

        val fullScreenIntent = buildLauncherPendingIntent(context)
        val channelId = createNotificationChannel(context, soundPath, vibrationEnabled)
        try {
            val notificationsEnabled = NotificationManagerCompat.from(context).areNotificationsEnabled()
            Log.d("KioskSessionAlarmReceiver", "areNotificationsEnabled=$notificationsEnabled")
            val manager = context.getSystemService(NotificationManager::class.java)
            Log.d("KioskSessionAlarmReceiver", "warning channel exists=${manager?.getNotificationChannel(channelId) != null}")
        } catch (_: Exception) {
        }
        val builder = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(android.R.drawable.stat_notify_more)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .setAutoCancel(true)
            .setOnlyAlertOnce(false)
            .setContentIntent(fullScreenIntent)
            .setFullScreenIntent(fullScreenIntent, true)

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            builder.setSound(resolveNotificationSoundUri(soundPath))
            if (vibrationEnabled) {
                builder.setVibrate(longArrayOf(0, 300, 200, 300))
            } else {
                builder.setVibrate(longArrayOf(0L))
            }
        }

        try {
            NotificationManagerCompat.from(context)
                .notify(SESSION_ALERT_NOTIFICATION_ID, builder.build())
            Log.d("KioskSessionAlarmReceiver", "warning notification posted")
        } catch (_: SecurityException) {
            Log.w("KioskSessionAlarmReceiver", "SecurityException posting warning notification")
        } catch (ex: Exception) {
            Log.w("KioskSessionAlarmReceiver", "Exception posting warning notification: ${ex.message}")
        }

    }

    private fun returnLauncherToFront(context: Context, sessionId: String, expiryMs: Long) {
        val launchIntent = Intent(context, MainActivity::class.java).apply {
            flags =
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
            putExtra(MainActivity.EXTRA_ENFORCE_CLOSE_RETURN, true)
            putExtra(EXTRA_SESSION_ID, sessionId)
            putExtra(EXTRA_SESSION_EXPIRY_MS, expiryMs)
            putExtra(MainActivity.EXTRA_FORCE_SCREEN_ON, true)
        }

        synchronized(SessionStateSynchronization.lock) {
            val prefs = context.getSharedPreferences(FLUTTER_PREFS_NAME, Context.MODE_PRIVATE)
            val activeId = prefs.getString("flutter.session_id", null)
            val activeExpiry = prefs.getLong("flutter.session_expires_at", 0L)
            if (activeId != sessionId || activeExpiry != expiryMs) {
                Log.i(logTag, "SESSION_RETURN_STALE_BEFORE_LAUNCH alarmSessionId=$sessionId activeSessionId=$activeId alarmExpiry=$expiryMs activeExpiry=$activeExpiry")
                return
            }
            if (CoinSessionAlarmState.isActiveFor(prefs, sessionId, System.currentTimeMillis())) {
                val saved = prefs.edit()
                    .putString(CoinSessionAlarmState.SUPPRESSED_WARNING_SESSION_ID_KEY, sessionId)
                    .putLong(CoinSessionAlarmState.SUPPRESSED_WARNING_EXPIRY_KEY, expiryMs)
                    .commit()
                Log.i(logTag, "SESSION_RETURN_SUPPRESSED coinSessionActive=true sessionId=$sessionId expiry=$expiryMs saved=$saved")
                return
            }
            try {
                context.startActivity(launchIntent)
                Log.i(logTag, "SESSION_RETURN_LAUNCH_SENT sessionId=$sessionId expiry=$expiryMs")
            } catch (error: Exception) {
                Log.e(logTag, "SESSION_RETURN_LAUNCH_FAILED sessionId=$sessionId expiry=$expiryMs", error)
            }
        }
    }

    private fun closeLastLaunchedApp(context: Context) {
        val prefs = context.getSharedPreferences(POLICY_PREFS_NAME, Context.MODE_PRIVATE)
        val fallbackPackage = prefs.getString(LAST_LAUNCHED_APP_KEY, null)
            ?.trim()
            .orEmpty()
        val targetPackages = resolvePackagesToClose(context, fallbackPackage)

        if (targetPackages.isEmpty()) {
            val debugSummary =
                "pkgs=<none> fallback=${if (fallbackPackage.isEmpty()) "<none>" else fallbackPackage}"
            context.getSharedPreferences(FLUTTER_PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(flutterKey("native_close_debug"), debugSummary)
                .apply()
            Log.d(logTag, "closeLastLaunchedApp $debugSummary")
            return
        }

        val revokedFromLockTask = revokePackageFromLockTaskAllowlist(context)
        var closeApplied = false
        val closeResults = targetPackages.map { targetPackage ->
            val suspension = temporarilySuspendAndRestorePackage(context, targetPackage)
            val hiddenByPolicy = temporarilyHideAndRestorePackage(context, targetPackage)
            val taskRemoved = removeTaskForPackage(context, targetPackage)
            closeApplied = closeApplied || suspension.suspensionApplied || hiddenByPolicy || taskRemoved
            "$targetPackage[suspendApplied=${suspension.suspensionApplied} restoreScheduled=${suspension.restorationScheduled} hidePolicyApplied=$hiddenByPolicy taskRemoved=$taskRemoved]"
        }
        val debugSummary =
            "pkgs=${closeResults.joinToString(",")} revoke=$revokedFromLockTask"

        context.getSharedPreferences(FLUTTER_PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(flutterKey("native_close_debug"), debugSummary)
            .apply()

        Log.d(logTag, "APP_CLOSE_RESULT policyApplied=$closeApplied $debugSummary")

        if (closeApplied) {
            prefs.edit().remove(LAST_LAUNCHED_APP_KEY).apply()
        } else {
            Log.d(logTag, "Retaining fallback package for retry: $fallbackPackage")
        }
    }

    private fun resolvePackagesToClose(
        context: Context,
        fallbackPackage: String
    ): List<String> {
        val targetPackages = LinkedHashSet<String>()
        val topPackage = resolveCurrentOpenAppPackage(context, "")

        if (
            topPackage.isNotBlank() &&
            topPackage != context.packageName &&
            topPackage != "com.android.settings"
        ) {
            targetPackages.add(topPackage)
        }

        if (
            fallbackPackage.isNotBlank() &&
            fallbackPackage != context.packageName &&
            fallbackPackage != "com.android.settings"
        ) {
            targetPackages.add(fallbackPackage)
        }

        return targetPackages.toList()
    }

    private fun revokePackageFromLockTaskAllowlist(context: Context): Boolean {
        val devicePolicyManager = context.getSystemService(DevicePolicyManager::class.java)
            ?: return false
        val adminComponent = ComponentName(context, KioskDeviceAdminReceiver::class.java)

        if (!devicePolicyManager.isDeviceOwnerApp(context.packageName)) {
            return false
        }

        return try {
            devicePolicyManager.setLockTaskPackages(
                adminComponent,
                arrayOf(context.packageName, "com.android.settings")
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                devicePolicyManager.setLockTaskFeatures(
                    adminComponent,
                    DevicePolicyManager.LOCK_TASK_FEATURE_NONE
                )
            }
            Log.d(
                logTag,
                "Revoked other packages from lock-task allowlist"
            )
            true
        } catch (error: Exception) {
            Log.w(
                logTag,
                "Failed to revoke lock-task allowlist: ${error.message}"
            )
            false
        }
    }

    private fun removeTaskForPackage(context: Context, targetPackage: String): Boolean {
        val removed = removeTasksForPackage(context, targetPackage)
        Log.i(logTag, "APP_TASK_REMOVAL package=$targetPackage removed=$removed")
        return removed
    }

    private fun removeTasksForPackage(context: Context, targetPackage: String): Boolean {
        if (targetPackage != context.packageName) {
            Log.i(logTag, "APP_TASK_REMOVAL_UNAVAILABLE package=$targetPackage reason=ActivityManager exposes only this app's tasks")
            return false
        }
        val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            ?: return false
        var removed = false

        activityManager.appTasks.forEach { task ->
            val topPackage = task.taskInfo?.topActivity?.packageName
            val basePackage = task.taskInfo?.baseActivity?.packageName
            if (topPackage == targetPackage || basePackage == targetPackage) {
                try {
                    task.finishAndRemoveTask()
                    removed = true
                    Log.d(logTag, "Removed app task for $targetPackage")
                } catch (error: Exception) {
                    Log.w(logTag, "Unable to remove app task for $targetPackage", error)
                }
            }
        }
        return removed
    }

    private fun resolveCurrentOpenAppPackage(
        context: Context,
        fallbackPackage: String
    ): String {
        val activityManager =
            context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager

        val topPackage = try {
            @Suppress("DEPRECATION")
            activityManager
                ?.getRunningTasks(5)
                ?.asSequence()
                ?.mapNotNull { taskInfo -> taskInfo.topActivity?.packageName }
                ?.firstOrNull { packageName ->
                    packageName.isNotBlank() && packageName != context.packageName
                }
                .orEmpty()
        } catch (_: Exception) {
            ""
        }

        if (topPackage.isNotEmpty()) {
            Log.d(
                logTag,
                "Resolved current open app package from running tasks: $topPackage"
            )
            return topPackage
        }

        if (fallbackPackage.isNotEmpty()) {
            Log.d(
                logTag,
                "Falling back to last launched app package: $fallbackPackage"
            )
        }

        return fallbackPackage
    }

    private fun temporarilyHideAndRestorePackage(
        context: Context,
        targetPackage: String
    ): Boolean {
        val devicePolicyManager = context.getSystemService(DevicePolicyManager::class.java)
            ?: return false
        val adminComponent = ComponentName(context, KioskDeviceAdminReceiver::class.java)

        if (!devicePolicyManager.isDeviceOwnerApp(context.packageName)) {
            return false
        }

        return try {
            val hidden = devicePolicyManager.setApplicationHidden(adminComponent, targetPackage, true)
            val restored = devicePolicyManager.setApplicationHidden(adminComponent, targetPackage, false)
            Log.d(
                logTag,
                "temporarilyHideAndRestorePackage package=$targetPackage hidden=$hidden restored=$restored"
            )
            hidden && restored
        } catch (error: Exception) {
            Log.w(
                logTag,
                "Failed to hide/unhide package $targetPackage: ${error.message}"
            )
            false
        }
    }

    private fun temporarilySuspendAndRestorePackage(
        context: Context,
        targetPackage: String
    ): PackageSuspensionResult {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            return PackageSuspensionResult(false, false)
        }

        val devicePolicyManager = context.getSystemService(DevicePolicyManager::class.java)
            ?: return PackageSuspensionResult(false, false)
        val adminComponent = ComponentName(context, KioskDeviceAdminReceiver::class.java)

        if (!devicePolicyManager.isDeviceOwnerApp(context.packageName)) {
            return PackageSuspensionResult(false, false)
        }

        return try {
            // Arm durable recovery before suspending, then move the deadline closer
            // once suspension succeeds. This also covers process death in between.
            val restoreAtMs = System.currentTimeMillis() + 10_000L
            if (!SuspendedPackageRecovery.record(context, targetPackage, restoreAtMs)) {
                Log.e(logTag, "PACKAGE_SUSPEND_ABORTED package=$targetPackage reason=restore marker could not be persisted")
                return PackageSuspensionResult(false, false)
            }
            val failedPackages = devicePolicyManager.setPackagesSuspended(
                adminComponent,
                arrayOf(targetPackage),
                true
            )
            if (failedPackages.isNotEmpty()) {
                SuspendedPackageRecovery.clear(context, targetPackage)
                Log.w(logTag, "Package suspend failed package=$targetPackage failures=${failedPackages.joinToString()}")
                return PackageSuspensionResult(false, false)
            }

            SuspendedPackageRecovery.schedule(
                context,
                devicePolicyManager,
                adminComponent,
                targetPackage,
                1500L,
                resetDeadline = true
            )
            Log.i(logTag, "PACKAGE_SUSPEND_RESULT package=$targetPackage suspended=true restorationScheduled=true")
            PackageSuspensionResult(true, true)
        } catch (error: Exception) {
            // Keep the persisted marker if the suspend may have succeeded before failure.
            Log.w(
                logTag,
                "Failed to suspend package $targetPackage: ${error.message}"
            )
            PackageSuspensionResult(false, false)
        }
    }

    private fun buildLauncherPendingIntent(context: Context): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags =
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
            putExtra(MainActivity.EXTRA_FORCE_SCREEN_ON, true)
        }

        return PendingIntent.getActivity(
            context,
            SESSION_ALERT_NOTIFICATION_ID,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun createNotificationChannel(
        context: Context,
        soundPath: String,
        vibrationEnabled: Boolean
    ): String {
        val channelId = if (soundPath.isBlank()) {
            SESSION_ALERT_CHANNEL_ID
        } else {
            "${SESSION_ALERT_CHANNEL_ID}_${soundPath.hashCode()}_${if (vibrationEnabled) "v" else "s"}"
        }

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return channelId
        }

        val manager = context.getSystemService(NotificationManager::class.java) ?: return channelId
        val soundUri = resolveNotificationSoundUri(soundPath)
        val existingChannel = manager.getNotificationChannel(channelId)
        if (existingChannel != null) {
            if (existingChannel.importance != NotificationManager.IMPORTANCE_HIGH ||
                existingChannel.shouldVibrate() != vibrationEnabled ||
                existingChannel.sound != soundUri
            ) {
                manager.deleteNotificationChannel(channelId)
            } else {
                return channelId
            }
        }

        val channel = NotificationChannel(
            channelId,
            "Session Alerts",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            enableVibration(vibrationEnabled)
            if (vibrationEnabled) {
                vibrationPattern = longArrayOf(0, 300, 200, 300)
            }
            setSound(
                soundUri,
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
            )
        }

        manager.createNotificationChannel(channel)
        return channelId
    }

    private fun resolveNotificationSoundUri(soundPath: String?): Uri {
        val normalizedPath = soundPath?.trim().orEmpty()
        if (normalizedPath.isNotBlank()) {
            val file = File(normalizedPath)
            if (file.exists()) {
                return Uri.fromFile(file)
            }
        }

        return RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
    }

    private fun flutterKey(key: String): String = "flutter.$key"
}
