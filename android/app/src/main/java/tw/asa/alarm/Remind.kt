package tw.asa.alarm

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import org.json.JSONArray
import java.time.LocalDateTime
import java.time.ZoneId

/** 日曆上的一個行程。 */
data class EventItem(val date: String, val time: String, val title: String, val location: String) {
    val key: String get() = date + "T" + time + "/" + Integer.toHexString(title.hashCode())
    val millis: Long
        get() = LocalDateTime.parse(date + "T" + time + ":00").atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
}

/** 行程提醒：同步時把之後幾天的行程存在手機上，行程開始前 N 分鐘由手機自己跳通知（連不上電腦也照跳）。 */
object Remind {
    const val ACTION = "tw.asa.alarm.REMIND"
    private const val CHANNEL = "asa_events"
    private const val MAX = 60                       // 一次最多排幾個，避免系統限制
    private const val FLAGS = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE

    private fun p(c: Context) = c.getSharedPreferences("asa", Context.MODE_PRIVATE)
    private fun am(c: Context) = c.getSystemService(Context.ALARM_SERVICE) as AlarmManager

    fun minutes(c: Context): Int = p(c).getInt("remindMin", 0)

    fun events(c: Context): List<EventItem> {
        val arr = JSONArray(p(c).getString("events", "[]") ?: "[]")
        return (0 until arr.length()).map { arr.getJSONObject(it) }.map {
            EventItem(it.getString("date"), it.getString("time"), it.optString("title"), it.optString("location"))
        }
    }

    /** 同步拿到的行程和提前分鐘數存起來，重新排通知。 */
    fun save(c: Context, events: JSONArray?, minutes: Int) {
        p(c).edit().putString("events", (events ?: JSONArray()).toString()).putInt("remindMin", minutes).apply()
        scheduleAll(c)
    }

    private fun pi(c: Context, e: EventItem, min: Int): PendingIntent {
        val i = Intent(c, AlarmReceiver::class.java)
            .setAction(ACTION)
            .setData(Uri.parse("asa://remind/" + Uri.encode(e.key)))
            .putExtra("time", e.time).putExtra("title", e.title).putExtra("location", e.location).putExtra("min", min)
        return PendingIntent.getBroadcast(c, 0, i, FLAGS)
    }

    /** 依本機存的行程重排所有提醒；之前排過、現在不需要的取消掉。 */
    fun scheduleAll(c: Context) {
        val min = minutes(c)
        val now = System.currentTimeMillis()
        val want = if (min <= 0) emptyList() else
            events(c).filter { it.millis - min * 60_000L > now }.sortedBy { it.millis }.take(MAX)
        val keys = want.map { it.key }.toSet()
        for (old in p(c).getStringSet("remindKeys", emptySet()) ?: emptySet()) {
            if (old !in keys) {
                val i = Intent(c, AlarmReceiver::class.java).setAction(ACTION).setData(Uri.parse("asa://remind/" + Uri.encode(old)))
                am(c).cancel(PendingIntent.getBroadcast(c, 0, i, FLAGS))
            }
        }
        for (e in want) {
            val at = e.millis - min * 60_000L
            try {
                am(c).setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi(c, e, min))
            } catch (_: SecurityException) {
                am(c).setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi(c, e, min))
            }
        }
        p(c).edit().putStringSet("remindKeys", HashSet(keys)).apply()
    }

    /** 時間到：跳通知。 */
    fun show(c: Context, intent: Intent) {
        val nm = c.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val ch = NotificationChannel(CHANNEL, tr("行程提醒", "Event reminders"), NotificationManager.IMPORTANCE_HIGH)
        ch.lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        nm.createNotificationChannel(ch)
        val time = intent.getStringExtra("time") ?: ""
        val title = intent.getStringExtra("title") ?: ""
        val loc = intent.getStringExtra("location") ?: ""
        val min = intent.getIntExtra("min", 0)
        val open = PendingIntent.getActivity(c, 5, Intent(c, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), FLAGS)
        val n = Notification.Builder(c, CHANNEL)
            .setSmallIcon(R.drawable.ic_bell)
            .setContentTitle("$time  $title")
            .setContentText(tr("$min 分鐘後開始", "Starts in $min min") + if (loc.isNotEmpty()) "・$loc" else "")
            .setCategory(Notification.CATEGORY_EVENT)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setAutoCancel(true)
            .setContentIntent(open)
            .build()
        try { nm.notify((intent.data?.toString() ?: title).hashCode(), n) } catch (_: SecurityException) { }
    }
}
