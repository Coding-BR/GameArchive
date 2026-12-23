package org.gamearchive.mobile

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import org.eclipse.jgit.api.Git
import java.io.OutputStream

interface ArchiveTarget {
    fun write(repo: Repo, revision: String, content: (OutputStream) -> Unit)
}

class SharedFolder(private val context: Context, private val tree: Uri): ArchiveTarget {
    companion object {
        val initial: Uri = DocumentsContract.buildDocumentUri("com.android.externalstorage.documents","primary:GameArchive")
        fun current(c: Context) = c.getSharedPreferences("app",Context.MODE_PRIVATE)
            .getString("shared_tree",null)?.let { SharedFolder(c,Uri.parse(it)) }
        fun save(c: Context, uri: Uri) {
            val dir = DocumentFile.fromTreeUri(c,uri)
            require(dir != null && dir.isDirectory && dir.canWrite()) { "Pasta sem permissão de escrita" }
            c.getSharedPreferences("app",Context.MODE_PRIVATE).edit().putString("shared_tree",uri.toString()).apply()
        }
    }
    fun description() = DocumentsContract.getTreeDocumentId(tree)
    override fun write(repo: Repo, revision: String, content: (OutputStream) -> Unit) {
        var dir = requireNotNull(DocumentFile.fromTreeUri(context,tree))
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
        val name = RepoUrl.name(repo.url).take(60)+"-"+repo.id.take(8)+"-"+revision+".zip"
        if (dir.findFile(name) != null) return
        val temp = dir.createFile("application/zip","partial-"+java.util.UUID.randomUUID()+".zip")
            ?: error("Não foi possível criar o ZIP")
        try {
            val out = context.contentResolver.openOutputStream(temp.uri,"w") ?: error("Pasta indisponível")
            out.use { content(it) }
            check(temp.renameTo(name)) { "O provedor não conseguiu finalizar o ZIP" }
        } catch (e: Exception) {
            temp.delete()
            throw e
        }
    }
}

fun Storage.publish(r: Repo, target: ArchiveTarget) {
    val revision = Git.open(resolve(r.path)).use { git ->
        val ref = git.repository.fullBranch
        val upstream = ref?.let { org.eclipse.jgit.lib.BranchConfig(git.repository.config,git.repository.branch).trackingBranch }
        (upstream?.let { git.repository.resolve(it) } ?: git.repository.resolve("HEAD"))?.name?.take(12) ?: "sem-head"
    }
    target.write(r,revision) { out -> export(r,out) }
}

fun Storage.inspectClone(r: Repo): Check {
    val root = resolve(r.path)
    val files = root.walkTopDown().onEnter { it.name != ".git" && !java.nio.file.Files.isSymbolicLink(it.toPath()) }
        .filter { !java.nio.file.Files.isSymbolicLink(it.toPath()) && it.isFile }
        .take(50001).map { Entry(it.relativeTo(root).invariantSeparatorsPath,it.length()) }.toList()
    return SourceCheck.inspect(files,files.size > 50000, r.kind == Kind.RECOMPILER, r.description)
}
