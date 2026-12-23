package org.gamearchive.mobile

import android.content.Context
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import java.io.OutputStream

class Storage(context: Context) {
    val root: File = (context.getExternalFilesDir("GameArchive")
        ?: File(context.filesDir, "GameArchive")).apply { mkdirs() }.canonicalFile
    fun resolve(relative: String): File {
        require(relative.isNotBlank())
        val f = File(root, relative).canonicalFile
        require(f.path.startsWith(root.path + File.separator)) { "Caminho fora do acervo" }
        return f
    }
    fun destinationSegments(r: Repo): List<String> = buildList {
        add(r.kind.label.replace("/", "-"))
        val routeFolder = Route.folderOf(r.route)
        if (routeFolder.isNotBlank()) add(routeFolder)
        add(r.platform.label.replace("/", "-"))
    }
    fun destinationLabel(r: Repo): String = destinationSegments(r).joinToString(" / ")
    fun destination(r: Repo): String {
        val name = RepoUrl.name(r.url).replace(Regex("[^A-Za-z0-9._-]"), "_").take(70)
        val routePart = if (r.route.isNotBlank()) r.route + "/" else ""
        return r.kind.name + "/" + routePart + r.platform.name + "/" + name + "-" + r.id
    }
    fun partial(id: String): File {
        require(id.matches(Regex("[0-9a-f]{24}")))
        return resolve(".staging/$id.partial")
    }
    fun clearPartial(id: String) {
        val f = partial(id)
        if (f.exists()) {
            // Only app-created staging directories are removed.
            require(f.name == "$id.partial" && f.parentFile?.name == ".staging")
            check(f.deleteRecursively()) { "Não foi possível limpar a cópia incompleta" }
        }
    }
    fun export(r: Repo, output: OutputStream) {
        val dir = resolve(r.path)
        require(dir.isDirectory)
        ZipOutputStream(output.buffered()).use { zip ->
            Files.walk(dir.toPath()).use { paths ->
                paths.filter { Files.isRegularFile(it, java.nio.file.LinkOption.NOFOLLOW_LINKS) }
                    .forEach { path ->
                        val relative = dir.toPath().relativize(path).toString().replace('\\', '/')
                        zip.putNextEntry(ZipEntry(relative))
                        Files.newInputStream(path).use { it.copyTo(zip) }
                        zip.closeEntry()
                    }
            }
        }
    }
}