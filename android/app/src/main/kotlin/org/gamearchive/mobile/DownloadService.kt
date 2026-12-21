package org.gamearchive.mobile

import android.app.*
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import org.eclipse.jgit.api.Git
import org.eclipse.jgit.lib.ProgressMonitor
import java.io.File
import java.util.concurrent.Executors

class DownloadService : Service() {
    companion object {
        const val START = "org.gamearchive.mobile.START"
        const val STOP = "org.gamearchive.mobile.STOP"
        const val CHANGED = "org.gamearchive.mobile.CHANGED"
        private const val CHANNEL = "downloads"
        private const val NOTIFICATION = 32
        private const val RESERVE = 512L * 1024 * 1024
        @Volatile var running = false
        @Volatile var progress = ""
    }
    private val executor = Executors.newSingleThreadExecutor()
    @Volatile private var cancelled = false
    private val notifications get() = getSystemService(NotificationManager::class.java)
    private fun notifyChanged() {
        sendBroadcast(Intent(CHANGED).setPackage(packageName))
    }
    private fun notification(text: String): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val stop = PendingIntent.getService(this, 1, Intent(this, DownloadService::class.java).setAction(STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("GameArchive")
            .setContentText(text.take(150))
            .setContentIntent(open).setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Pausar", stop).build()).build()
    }
    override fun onCreate() {
        super.onCreate()
        notifications.createNotificationChannel(NotificationChannel(CHANNEL, "Downloads", NotificationManager.IMPORTANCE_LOW))
    }
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) {
            cancelled = true
            return START_NOT_STICKY
        }
        startForeground(NOTIFICATION, notification("Preparando fila"))
        if (running) return START_NOT_STICKY
        running = true
        cancelled = false
        notifyChanged()
        executor.execute {
            val db = Catalog.get(this)
            val storage = Storage(this)
            try {
                db.recover()
                while (!cancelled) {
                    val r = db.all().firstOrNull { it.state == "queued_clone" || it.state == "queued_fetch" } ?: break
                    val fetch = r.state == "queued_fetch"
                    db.save(r.copy(state = if (fetch) "fetching" else "cloning", error = ""))
                    progress = r.title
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
                        }
                        override fun update(completedWork: Int) {
                            completed += completedWork
                            val now = SystemClock.elapsedRealtime()
                            if (now - last > 1000) {
                                last = now
                                if (storage.root.usableSpace < RESERVE) lowSpace = true
                                val pct = if (total > 0) " " + (completed * 100L / total).coerceAtMost(100) + "%" else ""
                                progress = r.title + " · " + task + pct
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
                            check(r.path.isNotBlank()) { "Clone local ausente" }
                            Git.open(storage.resolve(r.path)).use { git ->
                                git.fetch().setTimeout(45).setRemote("origin").setProgressMonitor(monitor).call()
                            }
                            check(!cancelled && !lowSpace) { "Atualização pausada" }
                            db.save(r.copy(state = "ready", error = ""))
                        } else {
                            storage.clearPartial(r.id)
                            val partial = storage.partial(r.id)
                            partial.parentFile?.mkdirs()
                            Git.cloneRepository().setURI(RepoUrl.gitEndpoint(r.url)).setTimeout(45).setDirectory(partial)
                                .setCloneAllBranches(true).setProgressMonitor(monitor).call().use { }
                            check(!cancelled && !lowSpace) { "Download pausado" }
                            val rel = storage.destination(r)
                            val final = storage.resolve(rel)
                            final.parentFile?.mkdirs()
                            check(!final.exists()) { "Destino já existe; arquivos preservados" }
                            check(partial.renameTo(final)) { "Falha ao mover clone concluído" }
                            db.save(r.copy(state = "ready", path = rel, error = ""))
                        }
                        val ready = requireNotNull(db.get(r.id))
                        try {
                            db.recordCheck(r.id, storage.inspectClone(ready))
                            SharedFolder.current(this)?.let { storage.publish(ready,it) }
                        } catch (e: Exception) {
                            db.save(ready.copy(error = "Clone salvo. Verifique a cópia compartilhada · " + e.message.orEmpty().take(100)))
                        }
                    } catch (e: Exception) {
                        val pause = cancelled || lowSpace
                        db.save(r.copy(state = if (pause) r.state else "error",
                            error = if (lowSpace) "Reserva de espaço atingida" else if (cancelled) "Pausado" else
                                (e.message ?: e.javaClass.simpleName).take(250)))
                        if (lowSpace) cancelled = true
                    }
                    notifyChanged()
                }
            } finally {
                progress = ""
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
        executor.shutdown()
        super.onDestroy()
    }
}