package com.dashcam.stitcher

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

/**
 * When a card (or USB card reader) is plugged in, offers to make today's trips with one tap.
 * Android announces new storage with ACTION_MEDIA_MOUNTED. It's one of the few broadcasts an app can still
 * receive from its manifest. The app doesn't read the card here: it only posts a notification, and the
 * card is read when the user taps it.
 */
class CardPlugReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MEDIA_MOUNTED) return
        val prefs = context.getSharedPreferences("settings", 0)
        if (!prefs.getBoolean("offerOnPlug", true) || prefs.getString("card", null) == null) return
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Card plugged in", NotificationManager.IMPORTANCE_DEFAULT))

        fun open(makeToday: Boolean, code: Int) = PendingIntent.getActivity(
            context, code,
            Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(EXTRA_MAKE_TODAY, makeToday),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val n = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_sdcard)
            .setContentTitle("Dashcam card plugged in")
            .setContentText("Make today's trips with your usual settings?")
            .setContentIntent(open(makeToday = false, code = 1))
            .addAction(0, "Make today's trips", open(makeToday = true, code = 2))
            .setAutoCancel(true)
            .build()
        nm.notify(NOTIFICATION_ID, n)
    }

    companion object {
        private const val CHANNEL = "card"
        const val NOTIFICATION_ID = 42
        const val EXTRA_MAKE_TODAY = "makeToday"
    }
}
