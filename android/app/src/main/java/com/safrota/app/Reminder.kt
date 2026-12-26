package com.safrota.app

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build

/** "Yola çıkma vakti" hatırlatması. Yalnız telefonda kurulur; aynı anda tek hatırlatma vardır. */
class Reminder : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            current(context)?.let { arm(context, it) }
            return
        }
        prefs(context).edit().clear().apply()
        val m = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        m.createNotificationChannel(NotificationChannel(CHANNEL, "Çıkış hatırlatması", NotificationManager.IMPORTANCE_HIGH))
        val open = PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
        m.notify(3, Notification.Builder(context, CHANNEL).setSmallIcon(R.drawable.ic_schedule).setContentTitle(intent.getStringExtra("title")).setContentText(intent.getStringExtra("text"))
            .setCategory(Notification.CATEGORY_REMINDER).setAutoCancel(true).setContentIntent(open).build())
    }

    companion object {
        private const val CHANNEL = "cikis"
        private const val EARLY_MS = 10 * 60_000L

        private fun pending(context: Context, start: String?): PendingIntent {
            val i = Intent(context, Reminder::class.java)
            if (start != null) i.putExtra("title", "Saat ${clock(start)} gibi yola çık").putExtra("text", prefs(context).getString("text", ""))
            return PendingIntent.getBroadcast(context, 7, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        }

        fun set(context: Context, r: Route) {
            val first = r.legs.firstOrNull { it.isRide }
            val text = first?.let { "${it.line}, ${clock(it.from.time)}, ${it.from.name}" } ?: "Yürüyerek ${duration(r.seconds)}"
            prefs(context).edit().putString("start", r.start).putString("text", text).apply()
            arm(context, r.start)
        }
        private fun arm(context: Context, start: String) {
            val at = (epoch(start) ?: return) - EARLY_MS
            val m = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            // İzin yoksa Android alarmı bir saate kadar geciktirebilir; en dar aralık 10 dakikadır.
            if (exact(context)) m.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pending(context, start))
            else m.setWindow(AlarmManager.RTC_WAKEUP, at - 5 * 60_000L, 10 * 60_000L, pending(context, start))
        }
        fun cancel(context: Context) {
            (context.getSystemService(Context.ALARM_SERVICE) as AlarmManager).cancel(pending(context, null))
            prefs(context).edit().clear().apply()
        }
        fun exact(context: Context) = Build.VERSION.SDK_INT < 31 || (context.getSystemService(Context.ALARM_SERVICE) as AlarmManager).canScheduleExactAlarms()
        /** Kurulu ve vakti geçmemiş hatırlatmanın yola çıkış saati. */
        fun current(context: Context) = prefs(context).getString("start", null)?.takeIf { (epoch(it) ?: 0) - EARLY_MS > System.currentTimeMillis() }
        private fun prefs(context: Context) = context.getSharedPreferences("hatirlatma", Context.MODE_PRIVATE)
    }
}
