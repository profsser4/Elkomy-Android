package com.elkomy.app

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage

const val PUSH_CHANNEL = "torflix_alerts"

/** قناة الإشعارات (أهمية عالية عشان الصوت والظهور على الشاشة المقفولة). آمن تنادي عليها أكتر من مرة. */
fun ensurePushChannel(ctx: Context) {
    if (Build.VERSION.SDK_INT < 26) return
    val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    if (nm.getNotificationChannel(PUSH_CHANNEL) == null)
        nm.createNotificationChannel(NotificationChannel(PUSH_CHANNEL, "تنبيهات TorFlix", NotificationManager.IMPORTANCE_HIGH))
}

class PushService : FirebaseMessagingService() {

    /** التوكن اتجدد: نحفظه ونبلّغ الصفحة تسجّله على السيرفر */
    override fun onNewToken(token: String) {
        getSharedPreferences("cfg", MODE_PRIVATE).edit().putString("fcm", token).apply()
        try { MainActivity.inst?.saveFcm(token) } catch (_: Throwable) {}
    }

    /**
     * التطبيق مقفول/في الخلفية: النظام بيعرض الإشعار لوحده (مش بيعدّي هنا).
     * التطبيق مفتوح قدامك: بنعرضه إحنا عشان يظهر برضه.
     */
    override fun onMessageReceived(m: RemoteMessage) {
        val title = m.notification?.title ?: m.data["title"] ?: "TorFlix"
        val body = m.notification?.body ?: m.data["body"] ?: return
        val url = m.data["url"] ?: ""
        val tag = m.data["tag"]?.takeIf { it.isNotEmpty() }
        ensurePushChannel(this)
        val open = PendingIntent.getActivity(
            this, (System.currentTimeMillis() % 100000).toInt(),
            Intent(this, MainActivity::class.java).putExtra("url", url)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val n = NotificationCompat.Builder(this, PUSH_CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle(title).setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true).setContentIntent(open).build()
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(tag, 3000, n)
        } catch (_: Throwable) {}
    }
}
