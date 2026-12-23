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
    val platforms = Platform.entries.filter { it != Platform.UNKNOWN && it != Platform.SWITCH_BOTH }
    fun prefs(c: Context) = c.getSharedPreferences("discovery", Context.MODE_PRIVATE)
    fun selected(c: Context) = platforms.firstOrNull { it.name == prefs(c).getString("platform","") } ?: Platform.X360
    fun routes(c: Context) = Route.monitors.filter { prefs(c).getBoolean("route_"+it.name,true) }
    fun autoUpdate(c: Context) = prefs(c).getBoolean("auto_update", true)
    fun start(c: Context, p: Platform, routes: List<Route>, autoUpdate: Boolean = true) {
        prefs(c).edit().apply {
            for (route in Route.monitors) putBoolean("route_"+route.name,route in routes)
        }.apply()
        prefs(c).edit().putBoolean("enabled",true).putBoolean("auto_update", autoUpdate)
            .putString("platform",p.name)
            .putString("status","Aguardando rede e agendamento").apply()
        val request = PeriodicWorkRequest.Builder(Monitor::class.java, 1, TimeUnit.HOURS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED)
                .setRequiresBatteryNotLow(true).build()).build()
        WorkManager.getInstance(c).enqueueUniquePeriodicWork(NAME, ExistingPeriodicWorkPolicy.CANCEL_AND_REENQUEUE, request)
    }
    fun announceUpdates(c: Context, count: Int, sampleTitle: String) {
        val nm = c.getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(CHANNEL, "Novas recompilações", NotificationManager.IMPORTANCE_HIGH)
        channel.setSound(Settings.System.DEFAULT_NOTIFICATION_URI, AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_NOTIFICATION).build())
        nm.createNotificationChannel(channel)
        if (!nm.areNotificationsEnabled()) return
        val open = Intent(c, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val pending = PendingIntent.getActivity(c, 102, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val text = if (count == 1) "$sampleTitle tem commits novos" else "$count repositórios têm commits novos (ex.: $sampleTitle)"
        nm.notify("updates", 102, Notification.Builder(c, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("Atualizações disponíveis")
            .setContentText(text)
            .setContentIntent(pending).setAutoCancel(true).build())
    }
    /** Compare local HEAD commit against remote HEAD via ls-remote and queue outdated repos for fetch. */
    fun checkLocalUpdates(c: Context, startIfPossible: Boolean): Pair<Int, Int> {
        val db = Catalog.get(c)
        val storage = Storage(c)
        val locals = db.all().filter { it.path.isNotBlank() && it.state == "ready" }
        var checked = 0
        var queued = 0
        var sampleTitle = ""
        for (r in locals) {
            val dir = runCatching { storage.resolve(r.path) }.getOrNull() ?: continue
            if (!java.io.File(dir, ".git").exists()) continue
            val localHead = runCatching {
                org.eclipse.jgit.api.Git.open(dir).use { it.repository.resolve("HEAD")?.name }
            }.getOrNull() ?: continue
            checked++
            val remoteHead = runCatching {
                org.eclipse.jgit.api.Git.lsRemoteRepository()
                    .setRemote(RepoUrl.gitEndpoint(r.url))
                    .setHeads(false).setTags(false).setTimeout(20).call()
                    .firstOrNull { it.name == "HEAD" }?.objectId?.name
            }.getOrNull() ?: continue
            if (!remoteHead.equals(localHead, ignoreCase = true)) {
                db.save(r.copy(state = "queued_fetch", error = ""))
                if (sampleTitle.isBlank()) sampleTitle = r.title
                queued++
            }
        }
        if (queued > 0) {
            announceUpdates(c, queued, sampleTitle)
            c.sendBroadcast(Intent(DownloadService.CHANGED).setPackage(c.packageName))
            if (startIfPossible && !DownloadService.running && storage.root.usableSpace >= 512L * 1024 * 1024) {
                runCatching {
                    c.startForegroundService(Intent(c, DownloadService::class.java).setAction(DownloadService.START))
                }
            }
        }
        return checked to queued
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
            .setContentTitle("Novo projeto · " + (Route.labelOf(r.route) ?: r.platform.label)).setContentText(r.title)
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
        val routes = Discovery.routes(ctx)
        val extra = linkedMapOf<String,Repo>()
        val round = prefs.getInt("route_round",0)
        val links = prefs.getStringSet("links",emptySet()).orEmpty().toMutableSet()
        val stale = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(7)
        fun fresh(id: String) = (prior[id]?.checked ?: 0L) > stale
        val saved = db.all().associateBy { it.id }
        val searchSwitch = Route.SWITCH_ANDROID in routes || p in setOf(Platform.SWITCH,Platform.SWITCH2)
        if (searchSwitch && active()) {
            // Enumerate recent public projects regardless of their title. Rotate focused queries too.
            val provider = RepoUrl.EDEN
            val edenRound = prefs.getInt("eden_round",0)
            val termsEden = listOf("native","switch","android","nx2")
            collect(provider) { Network.forgeSearch(provider,"",1 + (edenRound / 2) % 4) }
            collect(provider) { Network.forgeSearch(provider,termsEden[edenRound % termsEden.size],1) }
            val open = found.values.filter { it.url.startsWith("https://$provider/") && !fresh(it.id) }
            open.maxByOrNull(Signals::switchPriority)?.let { extra[it.id] = it }
            open.firstOrNull { it.id !in extra }?.let { extra[it.id] = it }
            prefs.edit().putInt("eden_round",edenRound+1).apply()
        }
        links.removeAll { fresh(RepoUrl.id("https://github.com/$it")) }
        fun addByPath(name: String) {
            if (!active()) return
            val url = RepoUrl.normalize("https://github.com/$name") ?: return
            val id = RepoUrl.id(url)
            if (fresh(id) || extra.containsKey(id)) return
            try {
                extra[id] = saved[id] ?: Network.publicGithub(url,github)
            } catch (e: HttpError) {
                if (e.code in listOf(404,451)) {
                    links.remove(name)
                    db.recordCheck(id,Check(Grade.UNCERTAIN,"Indisponível"))
                }
                else throw e
            }
        }
        for (route in routes) for (name in route.references) {
            if (!active()) return
            try { addByPath(name) } catch (e: Exception) { errors.add("GitHub "+reason(e)) }
        }
        // A related project can have a blank description and an unrelated name.
        if (routes.isNotEmpty()) {
            for (name in links.sorted().take(2)) {
                if (!active()) return
                try { addByPath(name) }
                catch (e: Exception) { errors.add("GitHub "+reason(e)) }
            }
        }
        // Revisit a catalog item with no platform clues, even when its README is absent.
        if (routes.isNotEmpty()) {
            val unresolved = saved.values.filter { it.platform == Platform.UNKNOWN && !it.reviewed &&
                it.url.startsWith("https://github.com/") && it.route.isEmpty() && !fresh(it.id) && it.id !in extra }
            if (unresolved.isNotEmpty()) {
                val lead = unresolved[round % unresolved.size]
                extra[lead.id] = lead
            }
        }
        val deepTerms = routes.map { it.searches[round % it.searches.size] } +
            if (p == Platform.X360) listOf(if (round % 2 == 0) "XenonRecomp" else "ReXGlue") else emptyList()
        for (termQuery in deepTerms) {
            if (!active()) return
            try {
                val matches = Network.githubSearch("$termQuery in:readme fork:true", 1 + (round / 5) % 3, github)
                    .filterNot { fresh(it.id) || it.id in extra }
                val lead = matches.firstOrNull { it.title.substringAfter('/').lowercase().let { name ->
                    !name.startsWith("awesome-") && !name.contains("launcher") && !name.contains("list-of") } }
                if (lead != null) extra[lead.id] = lead
            } catch (e: Exception) { errors.add("README "+reason(e)) }
        }
        prefs.edit().putInt("route_round",round+1).apply()
        val now = System.currentTimeMillis()
        val regular = found.values.filter { r ->
            val checked = prior[r.id]?.checked ?: 0L
            now - checked > TimeUnit.DAYS.toMillis(7) && SourceCheck.matches(r,p)
        }.sortedBy { if (db.get(it.id) == null) 0 else 1 }.take(10)
        val candidates = (extra.values.take(6) + regular.take(2) + extra.values + regular).distinctBy { it.id }
            .take(if (github.isNullOrBlank()) 8 else 10)
        var checked = 0
        val qualified = mutableListOf<Repo>()
        val inspections = mutableMapOf<String,Check>()
        val trees = db.knownTrees().toMutableSet()
        val needsReview = mutableListOf<Repo>()
        val blocked = mutableSetOf<String>()
        var tagged = 0
        val profiled = mutableListOf<Repo>()
        for (candidate in candidates) {
            var r = candidate
            val host = java.net.URI(r.url).host
            if (host in blocked) continue
            if (!active()) return
            try {
                val deep = r.id in extra
                val check = if (!deep) Network.inspect(r,github,true) else Network.inspect(candidate,github,true) { files, readme ->
                    val match = Signals.infer(candidate,readme,files,p)
                    val relevant = match != null && (match.route.isEmpty() ||
                        routes.any { it.name == match.route } ||
                        (match.route == Route.SWITCH_ANDROID.name && searchSwitch) ||
                        (match.route == Route.APPLE_CANDIDATE.name && Route.GTA_MAC in routes))
                    if (match != null && relevant) {
                        r = match
                        val name = r.url.removePrefix("https://github.com/")
                        val refs = Signals.related(readme,name).filterNot { fresh(RepoUrl.id("https://github.com/$it")) }
                        links.addAll(refs)
                    }
                    relevant || SourceCheck.matches(candidate,p)
                }
                if (!active()) return
                links.removeAll { it.equals(candidate.url.removePrefix("https://github.com/"),true) }
                checked++
                val new = db.get(r.id) == null
                if (check.tree.isNotEmpty() && !trees.add(check.tree) && new) {
                    db.recordCheck(r.id,check.copy(grade=Grade.UNCERTAIN,detail="Árvore Git repetida"))
                    continue
                }
                if (deep && (r.route.isNotEmpty() || r.platform != candidate.platform) && check.grade in setOf(Grade.SOURCE,Grade.PARTIAL)) {
                    val entry = r.copy(source="Monitor")
                    if (new) profiled.add(entry) else db.tagExisting(entry)
                    if (new) inspections[r.id] = check else db.recordCheck(r.id,check)
                    tagged++
                } else if (check.grade == Grade.SOURCE && new) {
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
        prefs.edit().putStringSet("links",links.sorted().take(150).toSet()).apply()
        val ai = if (ctx.getSharedPreferences("app",Context.MODE_PRIVATE).getBoolean("auto_ai",false))
            secrets.get("openrouter") else null
        val batch = qualified + profiled
        val verdicts = if (ai != null && batch.isNotEmpty()) try {
            Network.classifyAI(batch,ai).also {
                if (it.size != batch.size) errors.add("IA devolveu apenas "+it.size+" classificações válidas")
            }
        } catch (e: Exception) { errors.add("OpenRouter "+reason(e)); emptyMap() } else emptyMap()
        if (!active()) return
        for (r in needsReview) db.insert(r)
        var added = 0
        for (r in profiled) {
            if (!active()) return
            val suggestion = verdicts[r.id]
            val savedProfile = if (suggestion != null && suggestion.platform == r.platform && suggestion.kind == r.kind)
                r.copy(reviewed=true,evidence=r.evidence+" · "+suggestion.evidence) else r
            if (db.insert(savedProfile)) {
                added++
                val result = inspections.getValue(r.id)
                db.recordCheck(r.id,result)
                if (r.kind != Kind.REVIEW && result.grade == Grade.SOURCE) Discovery.announce(ctx,r)
            }
        }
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
        val updateSummary = if (Discovery.autoUpdate(ctx) && !DownloadService.running) {
            val (uChecked, uQueued) = Discovery.checkLocalUpdates(ctx, startIfPossible = true)
            if (uQueued > 0) " · $uQueued com commits novos" else if (uChecked > 0) " · $uChecked salvos verificados" else ""
        } else ""
        prefs.edit().putInt("cycle_"+p.name,cycle+1).apply()
        val time = java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT,java.text.DateFormat.SHORT).format(java.util.Date())
        status("$time · $checked inspeções · $added novos · $tagged por perfil"+
            (if (ai != null) " · IA "+verdicts.size else " · regras locais") +
            updateSummary +
            if (errors.isEmpty()) "" else "\n"+errors.joinToString(" · "))
    }
    private fun reason(e: Exception) = if (e is HttpError) "HTTP "+e.code else e.javaClass.simpleName
}
