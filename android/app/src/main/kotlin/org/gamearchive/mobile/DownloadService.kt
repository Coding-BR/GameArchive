package org.gamearchive.mobile

import android.app.*
import android.content.Intent
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import org.eclipse.jgit.api.Git
import org.eclipse.jgit.lib.Constants
import org.eclipse.jgit.lib.FileMode
import org.eclipse.jgit.lib.ProgressMonitor
import org.eclipse.jgit.revwalk.RevWalk
import org.eclipse.jgit.storage.file.WindowCacheConfig
import org.eclipse.jgit.treewalk.TreeWalk
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.Executors
import java.util.zip.ZipInputStream

class DownloadService : Service() {
    companion object {
        const val START = "org.gamearchive.mobile.START"
        const val STOP = "org.gamearchive.mobile.STOP"
        const val CHANGED = "org.gamearchive.mobile.CHANGED"
        private const val TAG = "GameArchiveDL"
        private const val CHANNEL = "downloads"
        private const val NOTIFICATION = 32
        private const val RESERVE = 512L * 1024 * 1024
        private const val TIMEOUT_SECONDS = 180

        @Volatile var running = false
        @Volatile var pausing = false
        @Volatile var progress = ""
        @Volatile var currentTitle = ""
        @Volatile var currentId = ""
        @Volatile var currentPercent = -1
        @Volatile var sessionDone = 0
        @Volatile var sessionTotal = 0
        @Volatile var lastSaved = ""
        @Volatile var lastError = ""
    }

    private val executor = Executors.newSingleThreadExecutor()
    @Volatile private var cancelled = false
    private val notifications get() = getSystemService(NotificationManager::class.java)

    private fun configureJGitForAndroid() {
        runCatching {
            val cfg = WindowCacheConfig()
            cfg.packedGitLimit = 64 * 1024 * 1024
            cfg.packedGitWindowSize = 32 * 1024
            // High threshold avoids JGit's InflaterInputStream path that closes cached Inflaters on Android ART.
            cfg.streamFileThreshold = 128 * 1024 * 1024
            cfg.isPackedGitMMAP = false
            cfg.install()
        }.onFailure { Log.w(TAG, "WindowCacheConfig failed", it) }
    }

    private fun notifyChanged() {
        sendBroadcast(Intent(CHANGED).setPackage(packageName))
    }

    private fun notification(text: String, ongoing: Boolean = true): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, DownloadService::class.java).setAction(STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val builder = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(if (pausing) "GameArchive · Pausando" else "GameArchive · Baixando")
            .setContentText(text.take(150))
            .setContentIntent(open)
            .setOngoing(ongoing)
        if (!pausing && ongoing) {
            builder.addAction(Notification.Action.Builder(null, "Pausar", stop).build())
        }
        return builder.build()
    }

    /** Safe working-tree checkout avoiding DirCacheCheckout InflaterCache crashes on Android ART. */
    private fun checkoutTreeSafely(git: Git, dir: File, title: String) {
        val repo = git.repository
        val headId = repo.resolve(Constants.HEAD) ?: error("HEAD não encontrado no repositório clonado")
        val canonicalBase = dir.canonicalPath + File.separator
        val reader = repo.newObjectReader()
        try {
            val commit = RevWalk(reader).use { it.parseCommit(headId) }
            val entries = mutableListOf<Pair<String, org.eclipse.jgit.lib.ObjectId>>()
            TreeWalk(reader).use { tw ->
                tw.addTree(commit.tree)
                tw.isRecursive = true
                while (tw.next() && !cancelled) {
                    val mode = tw.getFileMode(0)
                    if (mode == FileMode.TREE || mode == FileMode.SYMLINK || mode == FileMode.GITLINK) continue
                    entries.add(tw.pathString to tw.getObjectId(0))
                }
            }
            val total = entries.size
            var done = 0
            var last = 0L
            for ((path, oid) in entries) {
                if (cancelled) return
                val outFile = File(dir, path).canonicalFile
                if (!outFile.path.startsWith(canonicalBase)) continue
                outFile.parentFile?.mkdirs()
                var written = false
                for (attempt in 1..2) {
                    try {
                        val activeReader = if (attempt == 1) reader else repo.newObjectReader()
                        try {
                            val loader = activeReader.open(oid, Constants.OBJ_BLOB)
                            if (loader.size <= 32L * 1024 * 1024) {
                                val bytes = loader.getCachedBytes(32 * 1024 * 1024)
                                FileOutputStream(outFile).use { it.write(bytes) }
                            } else {
                                FileOutputStream(outFile).use { out -> loader.copyTo(out) }
                            }
                            written = true
                            break
                        } finally {
                            if (attempt > 1) activeReader.close()
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "Blob retry $attempt failed for $path: ${e.message}")
                        if (attempt == 2) throw e
                    }
                }
                if (!written) error("Falha ao extrair $path")
                done++
                val now = SystemClock.elapsedRealtime()
                if (now - last > 600 || done == total) {
                    last = now
                    val pct = if (total > 0) (done * 100L / total).coerceIn(0, 100).toInt() else -1
                    currentPercent = pct
                    progress = if (pausing) "Pausando $title…" else "$title · Extraindo $done/$total ($pct%)"
                    notifications.notify(NOTIFICATION, notification(progress))
                    notifyChanged()
                }
            }
        } finally {
            reader.close()
        }
    }

    /** Clone with pack transfer separated from working-tree checkout to avoid JGit InflaterCache crashes on Android ART. */
    private fun cloneRepo(url: String, dir: File, monitor: ProgressMonitor, shallow: Boolean, title: String) {
        val cmd = Git.cloneRepository()
            .setURI(RepoUrl.gitEndpoint(url))
            .setTimeout(TIMEOUT_SECONDS)
            .setDirectory(dir)
            .setCloneAllBranches(false)
            .setNoTags()
            .setNoCheckout(true)
            .setProgressMonitor(monitor)
        if (shallow) cmd.setDepth(1)
        cmd.call().use { git ->
            if (cancelled) return
            progress = "$title · Extraindo arquivos…"
            currentPercent = -1
            notifications.notify(NOTIFICATION, notification(progress))
            notifyChanged()
            checkoutTreeSafely(git, dir, title)
        }
    }

    private fun isRetryableCloneError(e: Exception): Boolean {
        val msg = (e.message.orEmpty() + " " + e.cause?.message.orEmpty()).lowercase()
        return msg.contains("inflater") ||
            msg.contains("unexpected end of") ||
            msg.contains("early eof") ||
            msg.contains("connection reset") ||
            msg.contains("shallow") ||
            msg.contains("depth") ||
            msg.contains("timed out")
    }

    /** Archive ZIP fallback only for GitHub/GitLab (never attempts hosts protected by anti-bot challenges). */
    private fun supportsArchiveFallback(url: String): Boolean {
        val host = runCatching { URI(url).host.lowercase() }.getOrNull() ?: return false
        return host == "github.com" || host == "gitlab.com"
    }

    private fun resolveArchiveUrl(url: String): Pair<String, String> {
        val uri = URI(url)
        val host = uri.host.lowercase()
        val path = uri.path.trim('/')
        return when (host) {
            "github.com" -> "https://api.github.com/repos/$path/zipball" to "head"
            "gitlab.com" -> {
                val enc = URLEncoder.encode(path, "UTF-8")
                "https://gitlab.com/api/v4/projects/$enc/repository/archive.zip" to "head"
            }
            else -> error("Fallback ZIP não suportado para $host")
        }
    }

    private fun downloadArchiveFallback(r: Repo, storage: Storage, db: Catalog): String {
        val (archiveUrl, revision) = resolveArchiveUrl(r.url)
        val tempZip = storage.resolve(".staging/${r.id}.archive.zip")
        tempZip.parentFile?.mkdirs()
        if (tempZip.exists()) tempZip.delete()

        val conn = (URL(archiveUrl).openConnection() as HttpURLConnection).apply {
            connectTimeout = 30_000
            readTimeout = 180_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "GameArchiveMobile/1.2.4")
        }
        try {
            val code = conn.responseCode
            check(code in 200..299) { "Falha ao baixar ZIP do servidor (HTTP $code)" }
            val total = conn.contentLengthLong
            var readTotal = 0L
            var last = 0L
            val buf = ByteArray(32 * 1024)
            conn.inputStream.use { input ->
                FileOutputStream(tempZip).use { output ->
                    while (!cancelled) {
                        val n = input.read(buf)
                        if (n < 0) break
                        output.write(buf, 0, n)
                        readTotal += n
                        val now = SystemClock.elapsedRealtime()
                        if (now - last > 800) {
                            last = now
                            check(storage.root.usableSpace >= RESERVE) { "Espaço livre abaixo de 512 MiB" }
                            val mb = String.format("%.1f MB", readTotal / (1024.0 * 1024.0))
                            val pct = if (total > 0) (readTotal * 100L / total).coerceIn(0, 100).toInt() else -1
                            currentPercent = pct
                            progress = if (pausing) {
                                "Pausando ${r.title}…"
                            } else if (pct >= 0) {
                                "${r.title} · ZIP $pct% ($mb)"
                            } else {
                                "${r.title} · ZIP ($mb baixados)"
                            }
                            notifications.notify(NOTIFICATION, notification(progress))
                            notifyChanged()
                        }
                    }
                }
            }
            check(!cancelled) { "Download pausado" }
        } finally {
            conn.disconnect()
        }

        val rel = storage.destination(r)
        val finalDir = storage.resolve(rel)
        if (!finalDir.exists()) {
            progress = "${r.title} · Extraindo arquivos…"
            currentPercent = -1
            notifications.notify(NOTIFICATION, notification(progress))
            notifyChanged()

            val extractTemp = storage.resolve(".staging/${r.id}.extract")
            if (extractTemp.exists()) extractTemp.deleteRecursively()
            extractTemp.mkdirs()
            val canonicalBase = extractTemp.canonicalPath + File.separator
            val buf = ByteArray(32 * 1024)
            ZipInputStream(FileInputStream(tempZip).buffered()).use { zis ->
                while (!cancelled) {
                    val entry = zis.nextEntry ?: break
                    val rawName = entry.name.replace('\\', '/')
                    val stripped = rawName.substringAfter('/', missingDelimiterValue = "")
                    if (stripped.isBlank() || stripped.contains("..")) {
                        zis.closeEntry(); continue
                    }
                    val outFile = File(extractTemp, stripped).canonicalFile
                    if (!outFile.path.startsWith(canonicalBase)) {
                        zis.closeEntry(); continue
                    }
                    if (entry.isDirectory) {
                        outFile.mkdirs()
                    } else {
                        outFile.parentFile?.mkdirs()
                        FileOutputStream(outFile).use { out ->
                            while (true) {
                                val n = zis.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                            }
                        }
                    }
                    zis.closeEntry()
                }
            }
            check(!cancelled) { "Download pausado" }
            finalDir.parentFile?.mkdirs()
            check(extractTemp.renameTo(finalDir)) { "Falha ao mover arquivos extraídos" }
        }

        db.save(r.copy(state = "ready", path = rel, error = ""))
        val ready = requireNotNull(db.get(r.id))
        db.recordCheck(r.id, storage.inspectClone(ready))

        val target = SharedFolder.current(this)
        if (target != null) {
            progress = "${r.title} · Compactando .tar.xz (LZMA2)…"
            currentPercent = -1
            notifications.notify(NOTIFICATION, notification(progress))
            notifyChanged()
            val (headSha, _) = storage.publishCompressed(ready, target, knownHead = r.head) { done, total ->
                val pct = if (total > 0) (done * 100L / total).coerceIn(0, 100).toInt() else -1
                currentPercent = pct
                progress = "${r.title} · Compactando .tar.xz $pct% ($done/$total)"
                notifications.notify(NOTIFICATION, notification(progress))
                notifyChanged()
            }
            if (headSha.isNotBlank()) db.save(ready.copy(head = headSha, error = ""))
            tempZip.delete()
            storage.deleteWorkingCopy(ready)
            return "${r.title} (.tar.xz) → ${storage.destinationLabel(ready)}"
        }
        tempZip.delete()
        return "${r.title} (salvo no app · ${storage.destinationLabel(ready)})"
    }

    private fun finalizeAndCompress(r: Repo, storage: Storage, db: Catalog, rel: String, knownHead: String = ""): String {
        val headSha = knownHead.ifBlank { storage.readHead(r.copy(path = rel)) }
        db.save(r.copy(state = "ready", path = rel, error = "", head = headSha))
        val ready = requireNotNull(db.get(r.id))
        return try {
            db.recordCheck(r.id, storage.inspectClone(ready))
            val target = SharedFolder.current(this)
            if (target != null) {
                progress = "${r.title} · Compactando .tar.xz (LZMA2)…"
                currentPercent = -1
                notifications.notify(NOTIFICATION, notification(progress))
                notifyChanged()
                var lastPctTime = 0L
                val (finalHead, _) = storage.publishCompressed(ready, target, knownHead = headSha) { done, total ->
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastPctTime > 700 || done == total) {
                        lastPctTime = now
                        val pct = if (total > 0) (done * 100L / total).coerceIn(0, 100).toInt() else -1
                        currentPercent = pct
                        progress = if (pausing) "Pausando ${r.title}…" else "${r.title} · Compactando .tar.xz $pct% ($done/$total)"
                        notifications.notify(NOTIFICATION, notification(progress))
                        notifyChanged()
                    }
                }
                if (finalHead.isNotBlank() && finalHead != ready.head) {
                    db.save(ready.copy(head = finalHead, error = ""))
                }
                // Free the internal uncompressed copy now that the .tar.xz archive is safely persisted.
                storage.deleteWorkingCopy(ready)
                "${r.title} (.tar.xz) → ${storage.destinationLabel(ready)}"
            } else {
                "${r.title} (salvo no app · ${storage.destinationLabel(ready)})"
            }
        } catch (e: Exception) {
            Log.e(TAG, "Post-clone compress failed for ${r.title}", e)
            val msg = "Clone salvo no app, falha ao compactar .tar.xz: " + (e.message ?: e.javaClass.simpleName).take(120)
            db.save(ready.copy(error = msg))
            lastError = "${r.title}: $msg"
            "${r.title} (salvo no app · sem .tar.xz)"
        }
    }

    override fun onCreate() {
        super.onCreate()
        configureJGitForAndroid()
        notifications.createNotificationChannel(
            NotificationChannel(CHANNEL, "Downloads", NotificationManager.IMPORTANCE_LOW)
        )
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) {
            if (running) {
                cancelled = true
                pausing = true
                progress = if (currentTitle.isNotBlank()) "Pausando $currentTitle…" else "Pausando fila…"
                notifications.notify(NOTIFICATION, notification(progress))
                notifyChanged()
            }
            return START_NOT_STICKY
        }
        startForeground(NOTIFICATION, notification("Preparando fila…"))
        if (running) {
            notifyChanged()
            return START_NOT_STICKY
        }
        running = true
        pausing = false
        cancelled = false
        lastError = ""
        currentPercent = -1
        sessionDone = 0
        progress = "Preparando fila…"
        notifyChanged()
        executor.execute {
            val db = Catalog.get(this)
            val storage = Storage(this)
            try {
                db.recover()
                val initialQueue = db.all().count { it.state == "queued_clone" || it.state == "queued_fetch" }
                sessionTotal = initialQueue
                if (initialQueue == 0) {
                    progress = "Nenhum item na fila"
                    return@execute
                }
                while (!cancelled) {
                    val r = db.all().firstOrNull { it.state == "queued_clone" || it.state == "queued_fetch" } ?: break
                    val fetch = r.state == "queued_fetch"
                    currentId = r.id
                    currentTitle = r.title
                    currentPercent = -1
                    db.save(r.copy(state = if (fetch) "fetching" else "cloning", error = ""))
                    progress = if (fetch) "Atualizando ${r.title}…" else "Iniciando clone de ${r.title}…"
                    notifications.notify(NOTIFICATION, notification(progress))
                    notifyChanged()
                    var last = 0L
                    var lowSpace = false
                    val monitor = object : ProgressMonitor {
                        private var task = ""
                        private var completed = 0
                        private var total = 0
                        override fun start(totalTasks: Int) {}
                        override fun beginTask(title: String?, totalWork: Int) {
                            task = title.orEmpty(); completed = 0; total = totalWork
                            currentPercent = if (total > 0) 0 else -1
                        }
                        override fun update(completedWork: Int) {
                            completed += completedWork
                            val now = SystemClock.elapsedRealtime()
                            if (now - last > 800) {
                                last = now
                                if (storage.root.usableSpace < RESERVE) lowSpace = true
                                val pct = if (total > 0) (completed * 100L / total).coerceIn(0, 100).toInt() else -1
                                currentPercent = pct
                                val pctText = if (pct >= 0) " $pct%" else ""
                                progress = if (pausing) "Pausando ${r.title}…" else "${r.title} · $task$pctText"
                                notifications.notify(NOTIFICATION, notification(progress))
                                notifyChanged()
                            }
                        }
                        override fun endTask() {}
                        override fun isCancelled() = cancelled || lowSpace
                        override fun showDuration(enabled: Boolean) {}
                    }
                    try {
                        check(storage.root.usableSpace >= RESERVE) { "Espaço livre abaixo da reserva de 512 MiB" }
                        if (fetch) {
                            val hasLocalGit = r.path.isNotBlank() && runCatching { File(storage.resolve(r.path), ".git").exists() }.getOrDefault(false)
                            if (hasLocalGit) {
                                val repoDir = storage.resolve(r.path)
                                var updatedHead = r.head
                                Git.open(repoDir).use { git ->
                                    val repo = git.repository
                                    val oldHead = repo.resolve(Constants.HEAD)?.name
                                    git.fetch().setTimeout(TIMEOUT_SECONDS).setRemote("origin").setProgressMonitor(monitor).call()
                                    check(!cancelled && !lowSpace) { "Atualização pausada" }
                                    val fullBranch = repo.fullBranch
                                    val tracking = fullBranch?.let {
                                        org.eclipse.jgit.lib.BranchConfig(repo.config, repo.branch).trackingBranch
                                    }
                                    val fetchedId = (tracking?.let { repo.resolve(it) }) ?: repo.resolve("FETCH_HEAD")
                                    if (fetchedId != null && fetchedId.name != oldHead) {
                                        val refTarget = if (fullBranch != null && fullBranch.startsWith("refs/heads/")) fullBranch else Constants.HEAD
                                        val refUpdate = repo.updateRef(refTarget)
                                        refUpdate.setNewObjectId(fetchedId)
                                        refUpdate.setForceUpdate(true)
                                        refUpdate.update()
                                        updatedHead = fetchedId.name
                                        progress = "${r.title} · Aplicando commits novos (${fetchedId.name.take(7)})…"
                                        currentPercent = -1
                                        notifications.notify(NOTIFICATION, notification(progress))
                                        notifyChanged()
                                        checkoutTreeSafely(git, repoDir, r.title)
                                    } else if (!oldHead.isNullOrBlank()) {
                                        updatedHead = oldHead
                                    }
                                }
                                lastSaved = finalizeAndCompress(r, storage, db, r.path, updatedHead)
                                sessionDone++
                            } else {
                                // Internal working copy was cleaned after .tar.xz compression: re-clone shallow to update the archive.
                                storage.clearPartial(r.id)
                                val partial = storage.partial(r.id)
                                partial.parentFile?.mkdirs()
                                progress = "${r.title} · Baixando nova revisão…"
                                notifications.notify(NOTIFICATION, notification(progress))
                                notifyChanged()
                                cloneRepo(r.url, partial, monitor, shallow = true, title = r.title)
                                check(!cancelled && !lowSpace) { "Atualização pausada" }
                                val rel = storage.destination(r)
                                val final = storage.resolve(rel)
                                final.parentFile?.mkdirs()
                                if (final.exists()) final.deleteRecursively()
                                check(partial.renameTo(final)) { "Falha ao mover revisão atualizada" }
                                lastSaved = finalizeAndCompress(r, storage, db, rel)
                                sessionDone++
                            }
                        } else {
                            storage.clearPartial(r.id)
                            val partial = storage.partial(r.id)
                            partial.parentFile?.mkdirs()
                            var usedArchiveFallback = false
                            var lastCloneError: Exception? = null
                            try {
                                cloneRepo(r.url, partial, monitor, shallow = true, title = r.title)
                            } catch (ce: Exception) {
                                Log.e(TAG, "Shallow clone failed for ${r.title}: ${ce.message}", ce)
                                lastCloneError = ce
                                if (!cancelled && !lowSpace && isRetryableCloneError(ce)) {
                                    storage.clearPartial(r.id)
                                    partial.parentFile?.mkdirs()
                                    progress = "Tentando novamente ${r.title} (modo completo)…"
                                    notifications.notify(NOTIFICATION, notification(progress))
                                    notifyChanged()
                                    try {
                                        cloneRepo(r.url, partial, monitor, shallow = false, title = r.title)
                                        lastCloneError = null
                                    } catch (ce2: Exception) {
                                        Log.e(TAG, "Full clone failed for ${r.title}: ${ce2.message}", ce2)
                                        if (!cancelled && !lowSpace && supportsArchiveFallback(r.url)) {
                                            storage.clearPartial(r.id)
                                            progress = "${r.title} · Baixando arquivo ZIP alternativo…"
                                            notifications.notify(NOTIFICATION, notification(progress))
                                            notifyChanged()
                                            lastSaved = downloadArchiveFallback(r, storage, db)
                                            usedArchiveFallback = true
                                            lastCloneError = null
                                        } else {
                                            lastCloneError = ce2
                                        }
                                    }
                                }
                            }
                            lastCloneError?.let { throw it }
                            check(!cancelled && !lowSpace) { "Download pausado" }
                            if (!usedArchiveFallback) {
                                val rel = storage.destination(r)
                                val final = storage.resolve(rel)
                                final.parentFile?.mkdirs()
                                if (final.exists()) {
                                    storage.clearPartial(r.id)
                                } else {
                                    check(partial.renameTo(final)) { "Falha ao mover clone concluído" }
                                }
                                lastSaved = finalizeAndCompress(r, storage, db, rel)
                            }
                            sessionDone++
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "Job failed for ${r.title}", e)
                        val pause = cancelled || lowSpace
                        val errMsg = when {
                            lowSpace -> "Espaço livre abaixo de 512 MiB"
                            cancelled -> "Pausado pelo usuário"
                            else -> (e.message ?: e.javaClass.simpleName).take(250)
                        }
                        db.save(r.copy(
                            state = if (pause) r.state else "error",
                            error = errMsg
                        ))
                        if (!pause) lastError = "${r.title}: $errMsg"
                        if (lowSpace) cancelled = true
                    }
                    notifyChanged()
                }
            } finally {
                progress = ""
                currentTitle = ""
                currentId = ""
                currentPercent = -1
                pausing = false
                running = false
                notifyChanged()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        cancelled = true
        pausing = true
        executor.shutdown()
        super.onDestroy()
    }
}
