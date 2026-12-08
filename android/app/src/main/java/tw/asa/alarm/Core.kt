package tw.asa.alarm

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.concurrent.thread

/** 一個鬧鐘：date = YYYY-MM-DD，time = HH:MM */
data class AlarmItem(val date: String, val time: String, val label: String) {
    val key: String get() = date + "T" + time
    val millis: Long
        get() = LocalDateTime.parse(date + "T" + time + ":00")
            .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
}

/** 本機儲存：伺服器設定、上次同步到的鬧鐘（電腦關機時照樣會響）。 */
object Store {
    private fun p(c: Context) = c.getSharedPreferences("asa", Context.MODE_PRIVATE)

    fun url(c: Context): String = (p(c).getString("url", "") ?: "").trim().trimEnd('/')
    fun token(c: Context): String = (p(c).getString("token", "") ?: "").trim()
    fun saveServer(c: Context, url: String, token: String) {
        p(c).edit().putString("url", url.trim()).putString("token", token.trim()).apply()
    }

    fun alarms(c: Context): List<AlarmItem> {
        val arr = JSONArray(p(c).getString("alarms", "[]") ?: "[]")
        val out = ArrayList<AlarmItem>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            out.add(AlarmItem(o.getString("date"), o.getString("time"), o.optString("label", tr("起床", "Wake up"))))
        }
        return out.sortedBy { it.millis }
    }

    fun setAlarms(c: Context, list: List<AlarmItem>) {
        val arr = JSONArray()
        for (a in list) arr.put(JSONObject().put("date", a.date).put("time", a.time).put("label", a.label))
        p(c).edit().putString("alarms", arr.toString()).apply()
    }

    fun status(c: Context): String = p(c).getString("status", tr("還沒同步過", "Never synced")) ?: ""
    fun setStatus(c: Context, s: String) { p(c).edit().putString("status", s).apply() }
    fun lastOk(c: Context): Boolean = p(c).getBoolean("lastOk", false)
    fun setLastOk(c: Context, ok: Boolean) { p(c).edit().putBoolean("lastOk", ok).apply() }

    /** 按下「我醒了」時取消掉的鬧鐘（date T time）。之後才新加的不在裡面，照樣會響。 */
    fun skipped(c: Context): Set<String> = p(c).getStringSet("skipped", emptySet()) ?: emptySet()
    fun setSkipped(c: Context, keys: Set<String>) { p(c).edit().putStringSet("skipped", HashSet(keys)).apply() }

    /** 起床時段：到這個時間點之前，每分鐘問電腦一次「有沒有人在叫我」。 */
    /** 鬧鐘鈴聲：使用者從手機裡選的音樂（空 = 系統預設鬧鐘鈴聲）。 */
    fun sound(c: Context): String = p(c).getString("sound", "") ?: ""
    fun soundName(c: Context): String = p(c).getString("soundName", "") ?: ""
    fun setSound(c: Context, uri: String, name: String) { p(c).edit().putString("sound", uri).putString("soundName", name).apply() }

    /** 鬧鐘音量（佔手機鬧鐘音量最大值的百分比）。被別人叫、起床確認沒按時一律最大聲。 */
    fun volume(c: Context): Int = p(c).getInt("volume", 50)
    fun setVolume(c: Context, v: Int) { p(c).edit().putInt("volume", v.coerceIn(5, 100)).apply() }

    /** 鬧鐘背景圖：使用者從手機裡選的照片（空 = 原本的漸層）。 */
    fun background(c: Context): String = p(c).getString("bg", "") ?: ""
    fun setBackground(c: Context, uri: String) { p(c).edit().putString("bg", uri).apply() }

    /** 鬧鐘音量要調成幾格（至少 1 格）。 */
    fun volumeSteps(c: Context, max: Int): Int = Math.round(max * volume(c) / 100f).coerceIn(1, max)

    /** 今天響過幾個鬧鐘（越晚題目越難）。 */
    fun ringsToday(c: Context): Int {
        val v = p(c).getString("rings", "") ?: ""
        return if (v.startsWith(java.time.LocalDate.now().toString() + ":")) v.substringAfter(":").toIntOrNull() ?: 0 else 0
    }
    fun addRing(c: Context) {
        p(c).edit().putString("rings", java.time.LocalDate.now().toString() + ":" + (ringsToday(c) + 1)).apply()
    }

    /** 從檔案選擇器拿到的檔案：保留讀取權限，回傳檔名（不含副檔名）。 */
    fun keep(c: Context, uri: Uri): String {
        try { c.contentResolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) { }
        var name = uri.lastPathSegment ?: ""
        try {
            c.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) name = it.getString(0) ?: name
            }
        } catch (_: Exception) { }
        return name.substringBeforeLast('.')
    }

    fun nudgeUntil(c: Context): Long = p(c).getLong("nudgeUntil", 0L)
    fun setNudgeUntil(c: Context, t: Long) { p(c).edit().putLong("nudgeUntil", t).apply() }
}

object Api {
    private fun open(c: Context, path: String): HttpURLConnection {
        val base = Store.url(c)
        if (base.isEmpty()) throw IllegalStateException(tr("尚未設定伺服器網址", "Server URL is not set"))
        val conn = URL(base + path).openConnection() as HttpURLConnection
        conn.connectTimeout = 8000
        conn.readTimeout = 8000
        conn.setRequestProperty("X-Token", Store.token(c))
        return conn
    }

    fun get(c: Context, path: String): String {
        val conn = open(c, path)
        try {
            val code = conn.responseCode
            if (code != 200) throw IllegalStateException(if (code == 401) tr("存取碼錯誤", "Wrong access code") else tr("伺服器回應 $code", "Server responded $code"))
            return conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    fun post(c: Context, path: String, body: JSONObject) {
        val conn = open(c, path)
        try {
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            conn.responseCode
        } finally {
            conn.disconnect()
        }
    }

    /** 回報鬧鐘事件給電腦（fired / dismissed / awake），失敗就算了。 */
    fun log(c: Context, action: String, item: AlarmItem?) {
        val app = c.applicationContext
        val now = LocalDateTime.now()
        val body = JSONObject()
            .put("action", action)
            .put("date", item?.date ?: now.toLocalDate().toString())
            .put("ts", now.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")))
        if (item != null) body.put("time", item.time)
        thread {
            try { post(app, "/api/phone/log", body) } catch (_: Exception) { }
        }
    }
}

object Scheduler {
    const val ACTION_FIRE = "tw.asa.alarm.FIRE"
    const val ACTION_SYNC = "tw.asa.alarm.SYNC"
    const val ACTION_NUDGE = "tw.asa.alarm.NUDGE"
    private const val NUDGE_EVERY = 60 * 1000L
    private const val SYNC_INTERVAL = 30 * 60 * 1000L
    private const val AWAKE_WINDOW = 3 * 60 * 60 * 1000L
    private const val FLAGS = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE

    private fun am(c: Context) = c.getSystemService(Context.ALARM_SERVICE) as AlarmManager

    private fun firePi(c: Context, item: AlarmItem): PendingIntent {
        val i = Intent(c, AlarmReceiver::class.java)
            .setAction(ACTION_FIRE)
            .setData(Uri.parse("asa://alarm/" + item.key))
            .putExtra("date", item.date).putExtra("time", item.time).putExtra("label", item.label)
        return PendingIntent.getBroadcast(c, 0, i, FLAGS)
    }

    private fun showPi(c: Context): PendingIntent =
        PendingIntent.getActivity(c, 1, Intent(c, MainActivity::class.java), FLAGS)

    /** 還沒響、也沒被「我醒了」取消的鬧鐘。 */
    fun upcoming(c: Context): List<AlarmItem> {
        val now = System.currentTimeMillis()
        val skip = Store.skipped(c)
        return Store.alarms(c).filter { it.millis > now && it.key !in skip }
    }

    private fun setExact(c: Context, at: Long, pi: PendingIntent) {
        try {
            am(c).setAlarmClock(AlarmManager.AlarmClockInfo(at, showPi(c)), pi)
        } catch (_: SecurityException) {
            am(c).setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
        }
    }

    fun scheduleAll(c: Context) {
        for (item in upcoming(c)) setExact(c, item.millis, firePi(c, item))
    }

    fun cancel(c: Context, item: AlarmItem) = am(c).cancel(firePi(c, item))

    /** 向電腦抓最新的鬧鐘清單。要在背景執行緒呼叫。連不上就沿用上次的。 */
    fun sync(c: Context): String {
        val stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("MM/dd HH:mm"))
        val msg = try {
            val js = JSONObject(Api.get(c, "/api/phone/alarms"))
            val arr = js.getJSONArray("alarms")
            // 已經過了的「關掉」紀錄清掉，還沒到的保留（電腦不知道手機關掉了哪幾個）
            val nowKey = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm"))
            Store.setSkipped(c, Store.skipped(c).filter { it > nowKey }.toSet())
            val fresh = ArrayList<AlarmItem>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                fresh.add(AlarmItem(o.getString("date"), o.getString("time"), o.optString("label", tr("起床", "Wake up"))))
            }
            val keys = fresh.map { it.key }.toSet()
            for (old in Store.alarms(c)) if (old.key !in keys) cancel(c, old)
            Store.setAlarms(c, fresh)
            scheduleAll(c)
            if (js.has("remind_minutes")) Remind.save(c, js.optJSONArray("events"), js.optInt("remind_minutes"))
            Store.setLastOk(c, true)
            tr("已同步 $stamp，接下來有 ${upcoming(c).size} 個鬧鐘", "Synced $stamp, ${upcoming(c).size} alarms ahead")
        } catch (e: Exception) {
            scheduleAll(c)
            Store.setLastOk(c, false)
            tr("同步失敗 $stamp：${e.message ?: e.javaClass.simpleName}（沿用上次的鬧鐘）", "Sync failed $stamp: ${e.message ?: e.javaClass.simpleName} (keeping the last alarms)")
        }
        Store.setStatus(c, msg)
        return msg
    }

    /** 30 分鐘後再同步一次。 */
    fun scheduleSyncTick(c: Context) {
        val pi = PendingIntent.getBroadcast(c, 2, Intent(c, AlarmReceiver::class.java).setAction(ACTION_SYNC), FLAGS)
        am(c).setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, System.currentTimeMillis() + SYNC_INTERVAL, pi)
    }

    /** 今天還沒響的鬧鐘（不含已經關掉的）。 */
    fun restToday(c: Context): List<AlarmItem> {
        val d = java.time.LocalDate.now().toString()
        return upcoming(c).filter { it.date == d }
    }

    /** 今天被關掉、還沒到時間的鬧鐘。 */
    fun skippedToday(c: Context): List<AlarmItem> {
        val d = java.time.LocalDate.now().toString()
        val now = System.currentTimeMillis()
        val skip = Store.skipped(c)
        return Store.alarms(c).filter { it.date == d && it.millis > now && it.key in skip }
    }

    /** 關掉今天剩下的鬧鐘：只在手機上做，不用連電腦；明天起照常。回傳關掉幾個。 */
    fun skipToday(c: Context): Int {
        val rest = restToday(c)
        for (a in rest) cancel(c, a)
        Store.setSkipped(c, Store.skipped(c) + rest.map { it.key })
        if (rest.isNotEmpty()) Api.log(c, "skip_rest", rest.first())
        return rest.size
    }

    /** 反悔：把今天關掉的鬧鐘排回去。 */
    fun unskipToday(c: Context): Int {
        val back = skippedToday(c)
        Store.setSkipped(c, Store.skipped(c) - back.map { it.key }.toSet())
        scheduleAll(c)
        return back.size
    }

    /** 「我醒了」：不再讓別人叫我起床。後面的鬧鐘不取消，照樣會響（要關掉另外選）。 */
    fun markAwake(c: Context) {
        stopNudgeWatch(c)
    }

    private fun nudgePi(c: Context): PendingIntent =
        PendingIntent.getBroadcast(c, 4, Intent(c, AlarmReceiver::class.java).setAction(ACTION_NUDGE), FLAGS)

    /** 鬧鐘響了之後的 3 小時內，每分鐘問一次有沒有人在叫我起床（互相叫起床）。 */
    fun startNudgeWatch(c: Context) {
        Store.setNudgeUntil(c, System.currentTimeMillis() + AWAKE_WINDOW)
        nextNudgeTick(c)
    }

    fun nextNudgeTick(c: Context) {
        if (System.currentTimeMillis() > Store.nudgeUntil(c)) return
        am(c).setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, System.currentTimeMillis() + NUDGE_EVERY, nudgePi(c))
    }

    fun stopNudgeWatch(c: Context) {
        Store.setNudgeUntil(c, 0L)
        am(c).cancel(nudgePi(c))
    }

    /** 問電腦一次。要在背景執行緒呼叫。回傳叫我的人的名字（沒有就 null）。 */
    fun checkNudge(c: Context): String? {
        return try {
            val js = JSONObject(Api.get(c, "/api/phone/nudge"))
            if (js.optBoolean("awake")) {         // 在網頁上按過「我醒了」：不用再問有沒有人叫我
                markAwake(c)
                null
            } else js.optJSONObject("nudge")?.optString("from")
        } catch (_: Exception) { null }
    }

    /** 起床確認：按「我醒了」5 分鐘後問一次還醒著嗎（再按一次「我醒了」會重新算 5 分鐘）。 */
    fun scheduleCheck(c: Context, seconds: Int = 5 * 60) {
        val now = LocalDateTime.now().plusSeconds(seconds.toLong())
        val i = Intent(c, AlarmReceiver::class.java)
            .setAction(ACTION_FIRE)
            .setData(Uri.parse("asa://check"))
            .putExtra("date", now.toLocalDate().toString()).putExtra("time", now.format(DateTimeFormatter.ofPattern("HH:mm")))
            .putExtra("label", tr("起床確認", "Wake check"))
            .putExtra("check", true)
        setExact(c, System.currentTimeMillis() + seconds * 1000L, PendingIntent.getBroadcast(c, 0, i, FLAGS))
    }

    /** 幾秒後響一個測試鬧鐘。 */
    fun testAlarm(c: Context, seconds: Int) {
        val now = LocalDateTime.now()
        val item = AlarmItem(now.toLocalDate().toString(), now.format(DateTimeFormatter.ofPattern("HH:mm")), tr("測試鬧鐘", "Test alarm"))
        val i = Intent(c, AlarmReceiver::class.java)
            .setAction(ACTION_FIRE)
            .setData(Uri.parse("asa://test"))
            .putExtra("date", item.date).putExtra("time", item.time).putExtra("label", item.label)
            .putExtra("test", true)
        setExact(c, System.currentTimeMillis() + seconds * 1000L, PendingIntent.getBroadcast(c, 0, i, FLAGS))
    }
}
