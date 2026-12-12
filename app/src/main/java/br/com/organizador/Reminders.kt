package br.com.organizador

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar

/**
 * Lembretes do Organizador: guarda, calcula a próxima vez e agenda alarmes.
 * Tudo fica só neste aparelho.
 */
object Reminders {
    const val CHANNEL_ALARM = "lembretes_despertador"
    const val CHANNEL_NOTIF = "lembretes_notificacao"
    const val ACTION_FIRE = "br.com.organizador.LEMBRETE"
    const val ACTION_SNOOZE = "br.com.organizador.ADIAR"
    const val ACTION_DONE = "br.com.organizador.CONCLUIDO"
    private const val PREFS = "lembretes"

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private fun config(ctx: Context) = ctx.getSharedPreferences("lembretes_config", Context.MODE_PRIVATE)

    /** true = toca como despertador (volume de alarme, repete até você ver). */
    fun alarmMode(ctx: Context): Boolean = config(ctx).getBoolean("despertador", true)
    fun setAlarmMode(ctx: Context, on: Boolean) = config(ctx).edit().putBoolean("despertador", on).apply()
    fun channel(ctx: Context): String = if (alarmMode(ctx)) CHANNEL_ALARM else CHANNEL_NOTIF

    fun all(ctx: Context): List<JSONObject> = prefs(ctx).all.values.mapNotNull { v ->
        (v as? String)?.let { s -> try { JSONObject(s) } catch (e: Exception) { null } }
    }

    fun get(ctx: Context, id: String): JSONObject? =
        prefs(ctx).getString(id, null)?.let { try { JSONObject(it) } catch (e: Exception) { null } }

    fun save(ctx: Context, r: JSONObject) {
        prefs(ctx).edit().putString(r.getString("id"), r.toString()).apply()
    }

    fun remove(ctx: Context, id: String) {
        cancel(ctx, id)
        prefs(ctx).edit().remove(id).apply()
        ctx.getSystemService(NotificationManager::class.java).cancel(id.hashCode())
    }

    /** Substitui todos os lembretes pela lista enviada pelo app. */
    fun replaceAll(ctx: Context, arr: JSONArray) {
        val keep = HashSet<String>()
        for (i in 0 until arr.length()) {
            val id = arr.optJSONObject(i)?.optString("id") ?: ""
            if (id.isNotEmpty()) keep.add(id)
        }
        for (old in all(ctx)) {
            val id = old.optString("id")
            if (!keep.contains(id)) remove(ctx, id)
        }
        for (i in 0 until arr.length()) {
            val r = arr.optJSONObject(i) ?: continue
            if (r.optString("id").isEmpty()) continue
            save(ctx, r)
            schedule(ctx, r)
        }
    }

    fun createChannel(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        try { nm.deleteNotificationChannel("lembretes") } catch (_: Exception) { }
        val pattern = longArrayOf(0, 700, 400, 700, 400, 700)
        if (nm.getNotificationChannel(CHANNEL_ALARM) == null) {
            val alarmSound = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            val ch = NotificationChannel(CHANNEL_ALARM, "Lembretes (despertador)", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Toca com o som e o volume de despertador e repete até você ver"
                enableVibration(true)
                vibrationPattern = pattern
                enableLights(true)
                setBypassDnd(true)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                setSound(
                    alarmSound,
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
            }
            nm.createNotificationChannel(ch)
        }
        if (nm.getNotificationChannel(CHANNEL_NOTIF) == null) {
            val ch = NotificationChannel(CHANNEL_NOTIF, "Lembretes (notificação)", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Toca uma vez com o som de notificação"
                enableVibration(true)
                vibrationPattern = pattern
                enableLights(true)
                setSound(
                    RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION),
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
            }
            nm.createNotificationChannel(ch)
        }
    }

    /** Próxima vez que o lembrete toca depois de [after], ou -1 se não toca mais. */
    fun next(r: JSONObject, after: Long): Long {
        val start = r.optLong("start", 0)
        if (start <= 0) return -1
        val rule = r.optString("rule", "once")
        val every = maxOf(1, r.optInt("every", 1))
        val until = r.optLong("until", 0)
        val count = r.optInt("count", 0)
        val days = HashSet<Int>()
        val ds = r.optJSONArray("days")
        if (ds != null) {
            for (i in 0 until ds.length()) days.add(ds.optInt(i))
        }
        val base = Calendar.getInstance().apply { timeInMillis = start }
        fun at(field: Int, n: Int): Long = (base.clone() as Calendar).apply { add(field, n) }.timeInMillis

        var t = start
        if (rule == "weekly" && days.isNotEmpty() && !days.contains(base.get(Calendar.DAY_OF_WEEK))) t = nextDay(t, days)
        var k = 0
        while (k < 200000) {
            if (count in 1..k) return -1
            if (until > 0 && t > until) return -1
            if (t > after) return t
            k++
            t = when (rule) {
                "daily" -> at(Calendar.DAY_OF_YEAR, k * every)
                "weekly" -> if (days.isEmpty()) at(Calendar.WEEK_OF_YEAR, k * every) else nextDay(t, days)
                "monthly" -> at(Calendar.MONTH, k * every)
                "yearly" -> at(Calendar.YEAR, k * every)
                else -> return -1
            }
        }
        return -1
    }

    private fun nextDay(t: Long, days: Set<Int>): Long {
        val c = Calendar.getInstance().apply { timeInMillis = t }
        do { c.add(Calendar.DAY_OF_YEAR, 1) } while (!days.contains(c.get(Calendar.DAY_OF_WEEK)))
        return c.timeInMillis
    }

    private fun alarmIntent(ctx: Context, id: String, snooze: Boolean, at: Long): PendingIntent {
        val i = Intent(ctx, ReminderReceiver::class.java)
            .setAction(ACTION_FIRE)
            .putExtra("id", id)
            .putExtra("snooze", snooze)
            .putExtra("at", at)
        val code = (id + if (snooze) "#adiado" else "#alarme").hashCode()
        return PendingIntent.getBroadcast(ctx, code, i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    private fun setExact(ctx: Context, t: Long, p: PendingIntent) {
        val am = ctx.getSystemService(AlarmManager::class.java)
        if (Build.VERSION.SDK_INT >= 31 && !am.canScheduleExactAlarms()) {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, t, p)
        } else {
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, t, p)
        }
    }

    /** Agenda a próxima vez. Retorna o horário agendado ou -1. */
    fun schedule(ctx: Context, r: JSONObject, after: Long = System.currentTimeMillis()): Long {
        val id = r.optString("id")
        val t = next(r, after)
        val am = ctx.getSystemService(AlarmManager::class.java)
        if (t < 0) {
            am.cancel(alarmIntent(ctx, id, false, 0))
            return -1
        }
        setExact(ctx, t, alarmIntent(ctx, id, false, t))
        r.put("pendingAt", t)
        save(ctx, r)
        return t
    }

    fun cancel(ctx: Context, id: String) {
        val am = ctx.getSystemService(AlarmManager::class.java)
        am.cancel(alarmIntent(ctx, id, false, 0))
        am.cancel(alarmIntent(ctx, id, true, 0))
    }

    fun rescheduleAll(ctx: Context) {
        for (r in all(ctx)) schedule(ctx, r)
    }

    /** Depois de ligar o celular: avisa o que tocaria enquanto ele estava desligado (até 3 dias). */
    fun fireMissed(ctx: Context) {
        val now = System.currentTimeMillis()
        for (r in all(ctx)) {
            val p = r.optLong("pendingAt", 0)
            if (p in 1 until now && now - p < 3L * 24 * 3600 * 1000) notify(ctx, r, late = true)
            r.put("pendingAt", 0)
            save(ctx, r)
            schedule(ctx, r)
        }
    }

    fun snooze(ctx: Context, id: String, minutes: Int) {
        val t = System.currentTimeMillis() + minutes * 60_000L
        setExact(ctx, t, alarmIntent(ctx, id, true, t))
    }

    fun canNotify(ctx: Context): Boolean =
        ctx.getSystemService(NotificationManager::class.java).areNotificationsEnabled() &&
            (Build.VERSION.SDK_INT < 33 ||
                ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED)

    fun notify(ctx: Context, r: JSONObject, late: Boolean = false) {
        createChannel(ctx)
        if (!canNotify(ctx)) return
        val id = r.optString("id")
        val nid = id.hashCode()
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val open = PendingIntent.getActivity(
            ctx, nid,
            Intent(ctx, MainActivity::class.java)
                .putExtra("open", id)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            flags
        )
        val snooze = PendingIntent.getBroadcast(
            ctx, nid + 1,
            Intent(ctx, ReminderReceiver::class.java).setAction(ACTION_SNOOZE).putExtra("id", id), flags
        )
        val done = PendingIntent.getBroadcast(
            ctx, nid + 2,
            Intent(ctx, ReminderReceiver::class.java).setAction(ACTION_DONE).putExtra("id", id), flags
        )
        val icon = Icon.createWithResource(ctx, R.drawable.ic_notif)
        val title = (if (late) "Atrasado: " else "") + r.optString("title").ifBlank { "Lembrete" }
        val text = r.optString("text").ifBlank { "Toque para abrir" }
        val alarm = alarmMode(ctx)
        val n = Notification.Builder(ctx, if (alarm) CHANNEL_ALARM else CHANNEL_NOTIF)
            .setSmallIcon(R.drawable.ic_notif)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(open)
            .setAutoCancel(true)
            .setCategory(Notification.CATEGORY_REMINDER)
            .setShowWhen(true)
            .addAction(Notification.Action.Builder(icon, "Adiar 10 min", snooze).build())
            .addAction(Notification.Action.Builder(icon, "Concluído", done).build())
            .build()
        if (alarm) n.flags = n.flags or Notification.FLAG_INSISTENT
        ctx.getSystemService(NotificationManager::class.java).notify(nid, n)
    }
}

/** Recebe os alarmes agendados e os botões da notificação. */
class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val id = intent.getStringExtra("id") ?: return
        val nm = ctx.getSystemService(NotificationManager::class.java)
        when (intent.action) {
            Reminders.ACTION_FIRE -> {
                val r = Reminders.get(ctx, id) ?: return
                r.put("pendingAt", 0)
                Reminders.save(ctx, r)
                Reminders.notify(ctx, r)
                if (!intent.getBooleanExtra("snooze", false)) {
                    val at = intent.getLongExtra("at", 0)
                    Reminders.schedule(ctx, r, maxOf(System.currentTimeMillis(), at))
                }
            }
            Reminders.ACTION_SNOOZE -> {
                nm.cancel(id.hashCode())
                Reminders.snooze(ctx, id, 10)
            }
            Reminders.ACTION_DONE -> nm.cancel(id.hashCode())
        }
    }
}

/** Reagenda tudo quando o celular liga, o app é atualizado ou o relógio muda. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        Reminders.createChannel(ctx)
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) Reminders.fireMissed(ctx) else Reminders.rescheduleAll(ctx)
    }
}
