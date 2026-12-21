package org.gamearchive.mobile

import android.app.*
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.provider.Settings
import androidx.work.*
import java.util.concurrent.TimeUnit

object Discovery {
    const val NAME = "gamearchive-discovery"
    const val CHANNEL = "recompilations"
    val platforms = Platform.entries.filter { it != Platform.UNKNOWN }
    fun prefs(c: Context) = c.getSharedPreferences("discovery", Context.MODE_PRIVATE)
    fun selected(c: Context) = platforms.firstOrNull { it.name == prefs(c).getString("platform","") } ?: Platform.X360
    fun start(c: Context, p: Platform) {
        prefs(c).edit().putBoolean("enabled",true).putString("platform",p.name)
            .putString("status","Aguardando rede e agendamento").apply()
        val request = PeriodicWorkRequest.Builder(Monitor::class.java, 1, TimeUnit.HOURS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED)
                .setRequiresBatteryNotLow(true).build()).build()
        WorkManager.getInstance(c).enqueueUniquePeriodicWork(NAME, ExistingPeriodicWorkPolicy.CANCEL_AND_REENQUEUE, request)
    }
    fun pause(c: Context) {
        prefs(c).edit().putBoolean("enabled",false).putString("status","Pausado").apply()
        WorkManager.getInstance(c).cancelUniqueWork(NAME)
    }
    fun announce(c: Context, r: Repo) {
        val nm = c.getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(CHANNEL, "Novas recompilações", NotificationManager.IMPORTANCE_HIGH)
        channel.setSound(Settings.System.DEFAULT_NOTIFICATION_URI, AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_NOTIFICATION).build())
        nm.createNotificationChannel(channel)
        if (!nm.areNotificationsEnabled()) return
        val open = Intent(c, MainActivity::class.java).putExtra("discoveries",true)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val pending = PendingIntent.getActivity(c, 101, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        nm.notify(r.id, 101, Notification.Builder(c, CHANNEL).setSmallIcon(android.R.drawable.stat_notify_more)
            .setContentTitle("Novo projeto de " + r.platform.label).setContentText(r.title)
            .setContentIntent(pending).setAutoCancel(true).build())
    }
}

class Monitor(c: Context, params: WorkerParameters) : Worker(c, params) {
    private val ctx = applicationContext
    private val prefs = Discovery.prefs(ctx)
    private val db = Catalog.get(ctx)
    private val secrets = Secrets(ctx)
    private fun active() = !isStopped && prefs.getBoolean("enabled",false)
    private fun status(text: String) {
        if (!active()) return
        prefs.edit().putString("status",text).apply()
        ctx.sendBroadcast(Intent(DownloadService.CHANGED).setPackage(ctx.packageName))
    }
    override fun doWork(): Result {
        if (!active()) return Result.success()
        status("Procurando projetos novos…")
        try {
            scan()
        } catch (e: Exception) {
            status("Ciclo interrompido · " + (e.message ?: "erro de rede").take(150))
        }
        return Result.success()
    }
    private fun scan() {
        val p = Discovery.selected(ctx)
        val cycle = prefs.getInt("cycle_"+p.name,0)
        val terms = when (p) {
            Platform.X360 -> listOf("\"Xbox 360\" recompilation","XenonRecomp","\"Xbox 360\" recompiler","ReXGlue","\"Xbox 360\" recompiled")
            Platform.SWITCH -> listOf("\"Nintendo Switch\" recompilation","\"Nintendo Switch\" recompiler")
            else -> listOf("\""+p.label+"\" recompilation","\""+p.label+"\" recompiler","\""+p.label+"\" recompiled")
        }
        val query = terms[cycle % terms.size]
        val page = 1 + (cycle / terms.size) % 3
        val github = secrets.get("github")
        val errors = mutableSetOf<String>()
        val found = linkedMapOf<String,Repo>()
        fun collect(host: String, search: () -> List<Repo>) {
            if (!active()) return
            if (prefs.getLong("after_$host",0) > System.currentTimeMillis()) {
                errors.add("$host em pausa por limite")
                return
            }
            try { for (r in search()) found[r.id] = r }
            catch (e: Exception) {
                if (e is HttpError && e.code == 429)
                    prefs.edit().putLong("after_$host",System.currentTimeMillis()+TimeUnit.HOURS.toMillis(2)).apply()
                errors.add(host + " " + reason(e))
            }
        }
        collect("GitHub") { Network.githubSearch(query, page, github, true) }
        val term = if (p == Platform.X360 && cycle % 2 == 0) "XenonRecomp" else "recomp"
        for (host in listOf("gitlab.com","codeberg.org")) collect(host) { Network.forgeSearch(host,term,page) }
        if (!active()) return
        val prior = db.checks()
        val now = System.currentTimeMillis()
        val candidates = found.values.filter { r ->
            val checked = prior[r.id]?.checked ?: 0L
            now - checked > TimeUnit.DAYS.toMillis(7) && SourceCheck.matches(r,p)
        }.sortedBy { if (db.get(it.id) == null) 0 else 1 }.take(10)
        var checked = 0
        val qualified = mutableListOf<Repo>()
        val inspections = mutableMapOf<String,Check>()
        val trees = db.knownTrees().toMutableSet()
        val needsReview = mutableListOf<Repo>()
        val blocked = mutableSetOf<String>()
        for (r in candidates) {
            val host = java.net.URI(r.url).host
            if (host in blocked) continue
            if (!active()) return
            try {
                val check = Network.inspect(r,github,true)
                if (!active()) return
                checked++
                val new = db.get(r.id) == null
                if (check.tree.isNotEmpty() && !trees.add(check.tree) && new) {
                    db.recordCheck(r.id,check.copy(grade=Grade.UNCERTAIN,detail="Árvore Git repetida"))
                    continue
                }
                if (check.grade == Grade.SOURCE && new) {
                    inspections[r.id] = check
                    qualified.add(r.copy(source = "Monitor", evidence = r.evidence + "\n" + check.detail))
                } else {
                    db.recordCheck(r.id,check)
                    if (check.grade == Grade.PARTIAL && db.get(r.id) == null)
                        needsReview.add(r.copy(source="Em desenvolvimento"))
                }
            } catch (e: Exception) {
                if (e is HttpError && e.code in listOf(403,429)) blocked.add(host)
                errors.add(host+" "+reason(e))
            }
        }
        if (!active()) return
        val ai = if (ctx.getSharedPreferences("app",Context.MODE_PRIVATE).getBoolean("auto_ai",false))
            secrets.get("openrouter") else null
        val verdicts = if (ai != null && qualified.isNotEmpty()) try {
            Network.classifyAI(qualified,ai).also {
                if (it.size != qualified.size) errors.add("IA devolveu apenas "+it.size+" classificações válidas")
            }
        } catch (e: Exception) { errors.add("OpenRouter "+reason(e)); emptyMap() } else emptyMap()
        if (!active()) return
        for (r in needsReview) db.insert(r)
        var added = 0
        for (r in qualified) {
            if (!active()) return
            val v = verdicts[r.id]
            val record = when {
                v == null -> r
                v.platform != p || v.kind !in listOf(Kind.RECOMPILER,Kind.PORT) -> {
                    db.recordCheck(r.id, Check(Grade.UNCERTAIN,"Classificação divergente. " + v.evidence))
                    continue
                }
                else -> r.copy(kind=v.kind, evidence=r.evidence+"\n"+v.evidence,reviewed=true)
            }
            if (db.insert(record)) {
                db.recordCheck(r.id, inspections.getValue(r.id))
                added++
                Discovery.announce(ctx,record)
            }
        }
        if (!active()) return
        prefs.edit().putInt("cycle_"+p.name,cycle+1).apply()
        val time = java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT,java.text.DateFormat.SHORT).format(java.util.Date())
        status("$time · "+found.size+" resultados · $checked inspeções · $added novos · "+needsReview.size+" em desenvolvimento"+
            (if (ai != null) " · IA "+verdicts.size else " · regras locais") +
            if (errors.isEmpty()) "" else "\n"+errors.joinToString(" · "))
    }
    private fun reason(e: Exception) = if (e is HttpError) "HTTP "+e.code else e.javaClass.simpleName
}
