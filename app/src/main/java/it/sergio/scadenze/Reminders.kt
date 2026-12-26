package it.sergio.scadenze

import android.Manifest
import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Calendar
import java.util.Locale

/** Avvisi di scadenza: la pagina salva qui i suoi dati, il telefono li controlla ogni mattina. */
object Reminders {
    private const val CHANNEL = "scadenze"
    private const val PREFS = "scadenze"
    private const val HOUR = 9

    private fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun saveData(c: Context, json: String) {
        prefs(c).edit().putString("data", json).apply()
        ScadenzeWidget.refresh(c)
    }

    fun datiSalvati(c: Context): String = prefs(c).getString("data", null) ?: ""

    private data class Item(val name: String, val d: Long, val remind: Int, val expiry: LocalDate, val tmc: Boolean = false)

    private fun data(c: Context): JSONObject? =
        prefs(c).getString("data", null)?.let { try { JSONObject(it) } catch (e: Exception) { null } }

    /** Per Piano vegano: solo quello che serve a cucinare (niente foto, niente lista della spesa). */
    fun dispensaJson(c: Context): String {
        val arr = data(c)?.optJSONArray("items") ?: return "[]"
        val out = JSONArray()
        for (i in 0 until arr.length()) {
            val it = arr.optJSONObject(i) ?: continue
            val o = JSONObject()
            for (k in listOf("name", "brand", "place", "expiry", "count", "openedAt", "tmc"))
                if (it.has(k) && !it.isNull(k)) o.put(k, it.get(k))
            out.put(o)
        }
        return out.toString()
    }

    /**
     * Voci della spesa mandate da Piano vegano, in attesa che la pagina le importi.
     * La lista vera la tiene la pagina: scriverci da qui rischierebbe di sovrascrivere le sue modifiche.
     */
    @Synchronized
    fun accodaSpesa(c: Context, json: String): Boolean {
        val nuove = try { JSONArray(json) } catch (e: Exception) { return false }
        val coda = JSONArray(spesaInArrivo(c))
        if (nuove.length() == 0 || coda.length() + nuove.length() > 1000) return false
        var id = prefs(c).getLong("spesaId", 0)
        for (i in 0 until nuove.length()) {
            val o = nuove.optJSONObject(i) ?: continue
            val n = o.optString("n").trim().take(120)
            if (n.isEmpty()) continue
            coda.put(JSONObject().put("id", ++id).put("n", n).put("q", o.optString("q").trim().take(120)).put("via", o.optBoolean("via")))
        }
        return prefs(c).edit().putString("spesaCoda", coda.toString()).putLong("spesaId", id).commit()
    }

    @Synchronized
    fun spesaInArrivo(c: Context): String = prefs(c).getString("spesaCoda", null) ?: "[]"

    /** La pagina ha salvato le voci fino a questo numero: quelle arrivate nel frattempo restano in coda. */
    @Synchronized
    fun spesaPresa(c: Context, fino: Long) {
        val coda = JSONArray(spesaInArrivo(c))
        val resto = JSONArray()
        for (i in 0 until coda.length()) coda.getJSONObject(i).let { if (it.getLong("id") > fino) resto.put(it) }
        prefs(c).edit().putString("spesaCoda", resto.toString()).commit()
    }

    /** Gli alimenti salvati dalla pagina, con i giorni che mancano alla scadenza (negativi se scaduti). */
    private fun items(o: JSONObject?, today: LocalDate): List<Item> {
        val arr = o?.optJSONArray("items") ?: return emptyList()
        val out = mutableListOf<Item>()
        for (i in 0 until arr.length()) {
            val it = arr.optJSONObject(i) ?: continue
            val expiry = try { LocalDate.parse(it.optString("expiry")) } catch (e: Exception) { continue }
            val remind = if (it.has("remind") && !it.isNull("remind")) it.optInt("remind", 3) else 3
            out += Item(it.optString("name"), ChronoUnit.DAYS.between(today, expiry), remind, expiry, it.optBoolean("tmc", false))
        }
        return out.sortedBy { it.d }
    }

    /** Testo del widget: quanti sono in scadenza e i primi cinque per data. */
    fun widgetText(c: Context): Pair<String, String> {
        val all = items(data(c), LocalDate.now())
        if (all.isEmpty()) return "Scadenze" to "Nessun alimento salvato.\nTocca per aprire l'app."
        val soon = all.count { it.d <= it.remind }
        val title = when (soon) {
            0 -> "Tutto sotto controllo"
            1 -> "1 alimento in scadenza"
            else -> "$soon alimenti in scadenza"
        }
        return title to all.take(5).joinToString("\n") { "${it.name} · ${when {
            it.d < 0 && it.tmc -> "oltre la data"
            it.d < -1 -> "scaduto da ${-it.d} giorni"
            it.d == -1L -> "scaduto ieri"
            else -> rel(it.d)
        }}" }
    }

    /** Come nella pagina: un mese dopo l'ultima copia, o alla fine del rinvio scelto. */
    private fun backupDue(o: JSONObject?, today: LocalDate): Boolean {
        if (o == null || (o.optJSONArray("items")?.length() ?: 0) == 0) return false
        val last = o.optString("lastBackup").takeIf { it.isNotEmpty() }?.let {
            try { LocalDate.parse(it).plusDays(30).toString() } catch (e: Exception) { null }
        } ?: ""
        val from = maxOf(last, o.optString("backupSnooze"))
        return from.isNotEmpty() && today.toString() >= from
    }

    fun canNotify(c: Context): Boolean {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(c, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return false
        return NotificationManagerCompat.from(c).areNotificationsEnabled()
    }

    fun notify(c: Context, title: String, body: String, id: Int = 1) {
        if (!canNotify(c)) return
        val nm = c.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Scadenze in arrivo", NotificationManager.IMPORTANCE_DEFAULT)
        )
        val open = PendingIntent.getActivity(
            c, 0,
            Intent(c, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val n = NotificationCompat.Builder(c, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(0xFF2E6B4E.toInt())
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        try {
            NotificationManagerCompat.from(c).notify(id, n)
        } catch (e: SecurityException) {
        }
    }

    /**
     * Un controllo al giorno alle 9, anche con il telefono in riposo. Se le 9 di oggi sono già passate
     * senza controllo (telefono spento, app chiusa a forza) lo si fa subito, invece di saltarlo.
     */
    fun schedule(c: Context) {
        if (Calendar.getInstance().get(Calendar.HOUR_OF_DAY) >= HOUR) check(c)
        val am = c.getSystemService(AlarmManager::class.java)
        val pi = PendingIntent.getBroadcast(
            c, 0, Intent(c, ReminderReceiver::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val next = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, HOUR); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
            if (timeInMillis <= System.currentTimeMillis()) add(Calendar.DAY_OF_YEAR, 1)
        }
        try {
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next.timeInMillis, pi)
        } catch (e: SecurityException) {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next.timeInMillis, pi)
        }
    }

    /**
     * Stesso criterio della pagina: prodotti che scadono tra oggi e i giorni di preavviso scelti.
     * In più, una volta sola, quelli la cui data è passata dopo l'ultimo controllo.
     */
    @Synchronized
    fun check(c: Context) {
        val p = prefs(c)
        val today = LocalDate.now()
        if (p.getString("lastCheck", "") == today.toString()) return
        // Senza permesso il controllo non conta come fatto: si riprova quando le notifiche sono attive
        if (!canNotify(c)) return
        val o = data(c) ?: return
        val ultimo = try { LocalDate.parse(p.getString("lastCheck", "")) } catch (e: Exception) { today.minusDays(1) }
        val dal = maxOf(ultimo, today.minusDays(7))
        val all = items(o, today)
        val scaduti = all.filter { it.expiry >= dal && it.d < 0 }
        val soon = all.filter { it.d in 0..it.remind.toLong() }
        p.edit().putString("lastCheck", today.toString()).apply()
        // Promemoria della copia dei dati, al massimo una volta a settimana
        if (backupDue(o, today) && p.getString("backupNotice", "")!! <= today.minusDays(7).toString()) {
            p.edit().putString("backupNotice", today.toString()).apply()
            notify(c, "Salva una copia dei tuoi dati", "È passato un mese dall'ultima copia. Apri l'app e tocca «Salva una copia»: se cambi telefono non perdi niente.", 2)
        }
        if (scaduti.isNotEmpty()) {
            val uno = scaduti.singleOrNull()
            notify(
                c,
                when {
                    uno == null -> "${scaduti.size} prodotti hanno passato la data"
                    uno.tmc -> "${uno.name}: passato il «preferibilmente entro»"
                    else -> "${uno.name} è scaduto"
                },
                if (uno != null) "La data era il ${uno.expiry.format(DateTimeFormatter.ofPattern("d MMMM yyyy", Locale.ITALIAN))}."
                else scaduti.take(3).joinToString(", ") { it.name } + if (scaduti.size > 3) "…" else ".",
                3
            )
        }
        if (soon.isEmpty()) return
        val title = if (soon.size == 1) "${soon[0].name} scade ${rel(soon[0].d)}"
        else "${soon.size} prodotti stanno per scadere"
        val body = if (soon.size == 1)
            "Scadenza ${soon[0].expiry.format(DateTimeFormatter.ofPattern("d MMMM yyyy", Locale.ITALIAN))}. Meglio consumarlo presto."
        else soon.take(3).joinToString(", ") { "${it.name} ${rel(it.d)}" } + if (soon.size > 3) "…" else "."
        notify(c, title, body)
    }

    private fun rel(d: Long) = when (d) {
        0L -> "oggi"
        1L -> "domani"
        else -> "tra $d giorni"
    }
}

class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        Reminders.check(context)
        Reminders.schedule(context) // l'avviso vale per un giorno solo: si prepara quello di domani
        ScadenzeWidget.refresh(context)
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) Reminders.schedule(context)
    }
}
