package org.gamearchive.mobile

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import org.eclipse.jgit.api.Git
import java.io.File
import java.io.OutputStream

interface ArchiveTarget {
    fun write(
        repo: Repo,
        revision: String,
        extension: String = "tar.xz",
        mimeType: String = "application/x-xz",
        replaceOldRevisions: Boolean = true,
        content: (OutputStream) -> Unit
    ): String
}

class SharedFolder(private val context: Context, private val tree: Uri) : ArchiveTarget {
    companion object {
        val initial: Uri = DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:GameArchive")
        fun current(c: Context) = c.getSharedPreferences("app", Context.MODE_PRIVATE)
            .getString("shared_tree", null)?.let { SharedFolder(c, Uri.parse(it)) }
        fun save(c: Context, uri: Uri) {
            val dir = DocumentFile.fromTreeUri(c, uri)
            require(dir != null && dir.isDirectory && dir.canWrite()) { "Pasta sem permissão de escrita" }
            c.getSharedPreferences("app", Context.MODE_PRIVATE).edit().putString("shared_tree", uri.toString()).apply()
        }
        fun archivePrefix(repo: Repo): String =
            RepoUrl.name(repo.url).take(60) + "-" + repo.id.take(8) + "-"
    }

    fun description() = DocumentsContract.getTreeDocumentId(tree)

    /** Walk the shared folder once and return all finalized archive file names (.tar.xz / .zip). */
    fun listArchiveNames(): Set<String> {
        val root = DocumentFile.fromTreeUri(context, tree) ?: return emptySet()
        if (!root.exists() || !root.isDirectory) return emptySet()
        val found = HashSet<String>()
        val stack = ArrayDeque<DocumentFile>()
        stack.addLast(root)
        while (stack.isNotEmpty()) {
            val dir = stack.removeLast()
            val children = runCatching { dir.listFiles() }.getOrNull() ?: continue
            for (child in children) {
                if (child.isDirectory) {
                    stack.addLast(child)
                } else {
                    val name = child.name.orEmpty()
                    if (!name.startsWith("partial-") && (name.endsWith(".tar.xz") || name.endsWith(".zip"))) {
                        found.add(name)
                    }
                }
            }
        }
        return found
    }

    override fun write(
        repo: Repo,
        revision: String,
        extension: String,
        mimeType: String,
        replaceOldRevisions: Boolean,
        content: (OutputStream) -> Unit
    ): String {
        var dir = requireNotNull(DocumentFile.fromTreeUri(context, tree))
        val segments = buildList {
            add(repo.kind.label.replace("/", "-"))
            val routeFolder = Route.folderOf(repo.route)
            if (routeFolder.isNotBlank()) add(routeFolder)
            add(repo.platform.label.replace("/", "-"))
        }
        for (segment in segments) {
            dir = dir.findFile(segment) ?: dir.createDirectory(segment) ?: error("Falha ao criar pasta $segment")
            require(dir.isDirectory)
        }
        val prefix = RepoUrl.name(repo.url).take(60) + "-" + repo.id.take(8) + "-"
        val name = "$prefix$revision.$extension"
        val existing = dir.findFile(name)
        if (existing != null) return name

        val temp = dir.createFile(mimeType, "partial-" + java.util.UUID.randomUUID() + ".$extension")
            ?: error("Não foi possível criar o arquivo .$extension")
        try {
            val out = context.contentResolver.openOutputStream(temp.uri, "w") ?: error("Pasta indisponível")
            out.use { content(it) }
            check(temp.renameTo(name)) { "O provedor não conseguiu finalizar o arquivo .$extension" }
        } catch (e: Exception) {
            temp.delete()
            throw e
        }

        if (replaceOldRevisions) {
            runCatching {
                dir.listFiles().forEach { f ->
                    val fn = f.name.orEmpty()
                    if (fn.startsWith(prefix) && fn != name && f.isFile) {
                        f.delete()
                    }
                }
            }
        }
        return name
    }
}

fun Storage.readHead(r: Repo): String {
    if (r.path.isBlank()) return r.head
    val dir = runCatching { resolve(r.path) }.getOrNull() ?: return r.head
    if (!File(dir, ".git").exists()) return r.head
    return runCatching {
        Git.open(dir).use { git ->
            val ref = git.repository.fullBranch
            val upstream = ref?.let { org.eclipse.jgit.lib.BranchConfig(git.repository.config, git.repository.branch).trackingBranch }
            (upstream?.let { git.repository.resolve(it) } ?: git.repository.resolve("HEAD"))?.name.orEmpty()
        }
    }.getOrDefault(r.head)
}

/** Compress clean repo (without .git) to solid .tar.xz (LZMA2 preset 8) and return (headSha, fileName). */
fun Storage.publishCompressed(
    r: Repo,
    target: ArchiveTarget,
    knownHead: String = "",
    onProgress: ((Int, Int) -> Unit)? = null
): Pair<String, String> {
    val head = knownHead.ifBlank { readHead(r) }
    val revision = head.take(12).ifBlank { "sem-head" }
    val name = target.write(r, revision, extension = "tar.xz", mimeType = "application/x-xz", replaceOldRevisions = true) { out ->
        exportTarXz(r, out, skipGit = true, onFileProgress = onProgress)
    }
    return head to name
}

fun Storage.inspectClone(r: Repo): Check {
    val root = resolve(r.path)
    val files = root.walkTopDown().onEnter { it.name != ".git" && !java.nio.file.Files.isSymbolicLink(it.toPath()) }
        .filter { !java.nio.file.Files.isSymbolicLink(it.toPath()) && it.isFile }
        .take(50001).map { Entry(it.relativeTo(root).invariantSeparatorsPath, it.length()) }.toList()
    return SourceCheck.inspect(files, files.size > 50000, r.kind == Kind.RECOMPILER, r.description)
}
