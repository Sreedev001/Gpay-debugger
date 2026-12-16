package com.personal.gpayledger

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.database.ContentObserver
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.Log

/**
 * Keeps the accessibility reader switched on.
 *
 * Android (and OEM skins such as OriginOS/Funtouch) switch accessibility services off after an
 * app update, a crash, or when they clean up background apps. An app cannot enable an
 * accessibility service on its own unless it holds WRITE_SECURE_SETTINGS, which is granted once
 * over adb:
 *
 *   adb shell pm grant com.personal.gpayledger android.permission.WRITE_SECURE_SETTINGS
 *
 * With that permission this guard turns the service back on within a moment of it being
 * switched off, also after reboots and updates.
 */
object AccessibilityGuard {
    private const val PREFS = "guard"
    private const val KEY_AUTO = "auto_keep_on"
    const val ADB_COMMAND =
        "adb shell pm grant com.personal.gpayledger android.permission.WRITE_SECURE_SETTINGS"

    @Volatile
    var cycling = false

    private fun prefs(ctx: Context) =
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun autoEnabled(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_AUTO, true)

    fun setAuto(ctx: Context, value: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_AUTO, value).apply()
    }

    fun component(ctx: Context): ComponentName =
        ComponentName(ctx.applicationContext, GPayReaderService::class.java)

    fun canWrite(ctx: Context): Boolean =
        ctx.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) ==
            PackageManager.PERMISSION_GRANTED

    private fun enabledList(ctx: Context): List<String> {
        val raw = Settings.Secure.getString(
            ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return emptyList()
        return raw.split(':').filter { it.isNotBlank() }
    }

    fun isEnabled(ctx: Context): Boolean {
        val me = component(ctx)
        return enabledList(ctx).any { ComponentName.unflattenFromString(it) == me }
    }

    /** Turns the service on if it is off. Returns true when it is on afterwards. */
    fun ensureEnabled(ctx: Context): Boolean {
        if (!autoEnabled(ctx) || !canWrite(ctx) || cycling) return isEnabled(ctx)
        return try {
            val cr = ctx.contentResolver
            if (!isEnabled(ctx)) {
                val updated = (enabledList(ctx) + component(ctx).flattenToString()).joinToString(":")
                Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, updated)
                ServiceHealth.mark(ctx, "auto_reenabled")
            }
            if (Settings.Secure.getInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 0) != 1) {
                Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
            }
            true
        } catch (t: Throwable) {
            ServiceHealth.mark(ctx, "error", "guard: ${t.javaClass.simpleName}")
            false
        }
    }

    /** Switches the service off and on again to force Android to rebind a dead connection. */
    fun cycle(ctx: Context) {
        if (!canWrite(ctx) || cycling) return
        try {
            val cr = ctx.contentResolver
            val me = component(ctx)
            val without = enabledList(ctx).filter { ComponentName.unflattenFromString(it) != me }
            cycling = true
            Settings.Secure.putString(
                cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, without.joinToString(":")
            )
            ServiceHealth.mark(ctx, "cycled", "rebinding stale service")
            Handler(Looper.getMainLooper()).postDelayed({
                cycling = false
                ensureEnabled(ctx)
            }, 800)
        } catch (t: Throwable) {
            cycling = false
        }
    }
}

class KeepAliveService : Service() {

    companion object {
        private const val CH_KEEP = "keepalive"
        private const val CH_ALERT = "alerts"
        private const val ID_KEEP = 1
        private const val ID_ALERT = 2

        fun start(context: Context) {
            try {
                context.applicationContext.startForegroundService(
                    Intent(context.applicationContext, KeepAliveService::class.java)
                )
            } catch (t: Throwable) {
                Log.w("GPayLedger", "Could not start keep-alive service", t)
            }
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private var misses = 0
    private var lastText = ""
    private var alertShown = false

    private val observer = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean) {
            runCheck()
        }
    }

    private val tick = object : Runnable {
        override fun run() {
            runCheck()
            handler.postDelayed(this, 20_000)
        }
    }

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CH_KEEP, "Background reader", NotificationManager.IMPORTANCE_LOW)
        )
        nm.createNotificationChannel(
            NotificationChannel(CH_ALERT, "Reader stopped", NotificationManager.IMPORTANCE_HIGH)
        )
        try {
            val n = buildKeepNotification(statusText())
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(ID_KEEP, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(ID_KEEP, n)
            }
        } catch (t: Throwable) {
            Log.w("GPayLedger", "startForeground failed", t)
            ServiceHealth.mark(this, "error", "foreground: ${t.javaClass.simpleName}")
            stopSelf()
            return
        }
        try {
            contentResolver.registerContentObserver(
                Settings.Secure.getUriFor(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES),
                false,
                observer
            )
        } catch (_: Throwable) {
        }
        handler.post(tick)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Swiping the app away must not stop the watchdog; start again right away.
        start(this)
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        handler.removeCallbacks(tick)
        try {
            contentResolver.unregisterContentObserver(observer)
        } catch (_: Throwable) {
        }
        super.onDestroy()
    }

    private fun runCheck() {
        try {
            if (AccessibilityGuard.autoEnabled(this) && AccessibilityGuard.canWrite(this)) {
                AccessibilityGuard.ensureEnabled(this)
                if (AccessibilityGuard.isEnabled(this) && !GPayReaderService.connected &&
                    !AccessibilityGuard.cycling
                ) {
                    misses++
                    if (misses >= 3) {
                        misses = 0
                        AccessibilityGuard.cycle(this)
                    }
                } else {
                    misses = 0
                }
            }
            updateAlert()
            updateKeepNotification()
        } catch (t: Throwable) {
            ServiceHealth.mark(this, "error", "watchdog: ${t.javaClass.simpleName}")
        }
    }

    private fun statusText(): String = when {
        GPayReaderService.connected -> "Reader active - watching Google Pay"
        AccessibilityGuard.canWrite(this) && AccessibilityGuard.autoEnabled(this) ->
            "Reader reconnecting..."
        else -> "Reader is off - tap to turn it on"
    }

    private fun openAppIntent(): PendingIntent = PendingIntent.getActivity(
        this, 0, Intent(this, MainActivity::class.java),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    private fun buildKeepNotification(text: String): Notification =
        Notification.Builder(this, CH_KEEP)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("GPay Ledger")
            .setContentText(text)
            .setContentIntent(openAppIntent())
            .setOngoing(true)
            .build()

    private fun updateKeepNotification() {
        val text = statusText()
        if (text == lastText) return
        lastText = text
        getSystemService(NotificationManager::class.java)
            .notify(ID_KEEP, buildKeepNotification(text))
    }

    /** Without the adb grant the app cannot re-enable itself, so ask the person instead. */
    private fun updateAlert() {
        val nm = getSystemService(NotificationManager::class.java)
        val needsHelp = !AccessibilityGuard.isEnabled(this) && !AccessibilityGuard.canWrite(this)
        if (needsHelp && !alertShown) {
            alertShown = true
            val pi = PendingIntent.getActivity(
                this, 1, Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            nm.notify(
                ID_ALERT,
                Notification.Builder(this, CH_ALERT)
                    .setSmallIcon(R.drawable.ic_stat)
                    .setContentTitle("GPay Ledger reader is off")
                    .setContentText("Tap to turn the accessibility switch back on")
                    .setContentIntent(pi)
                    .setAutoCancel(true)
                    .build()
            )
        } else if (!needsHelp && alertShown) {
            alertShown = false
            nm.cancel(ID_ALERT)
        }
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        when (intent?.action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED -> {
                // Re-enable first (needs no foreground service), then start the watchdog.
                AccessibilityGuard.ensureEnabled(context)
                KeepAliveService.start(context)
            }
        }
    }
}
