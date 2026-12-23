package org.gamearchive.mobile

import android.content.Context
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.tukaani.xz.LZMA2Options
import org.tukaani.xz.XZOutputStream
import java.io.File
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class Storage(context: Context) {
    val root: File = (context.getExternalFilesDir("GameArchive")
        ?: File(context.filesDir, "GameArchive")).apply { mkdirs() }.canonicalFile

    fun resolve(relative: String): File {
        require(relative.isNotBlank())
        val f = File(root, relative).canonicalFile
        require(f.path.startsWith(root.path + File.separator)) { "Caminho fora do acervo" }
        return f
    }

    fun hasWorkingCopy(r: Repo): Boolean =
        r.path.isNotBlank() && runCatching { resolve(r.path).isDirectory }.getOrDefault(false)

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

    fun deleteWorkingCopy(r: Repo) {
        if (r.path.isBlank()) return
        val dir = runCatching { resolve(r.path) }.getOrNull() ?: return
        if (dir.exists() && dir.isDirectory && dir.path.startsWith(root.path + File.separator)) {
            dir.deleteRecursively()
        }
    }

    /** Export as clean ZIP (Deflater BEST_COMPRESSION, without .git by default). */
    fun export(r: Repo, output: OutputStream, skipGit: Boolean = true) {
        val dir = resolve(r.path)
        require(dir.isDirectory)
        ZipOutputStream(output.buffered()).use { zip ->
            zip.setLevel(Deflater.BEST_COMPRESSION)
            val base = dir.toPath()
            Files.walk(base).use { paths ->
                paths.filter { p ->
                    if (!Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) return@filter false
                    if (!skipGit) return@filter true
                    val rel = base.relativize(p).toString().replace('\\', '/')
                    rel != ".git" && !rel.startsWith(".git/")
                }.forEach { path ->
                    val relative = base.relativize(path).toString().replace('\\', '/')
                    zip.putNextEntry(ZipEntry(relative))
                    Files.newInputStream(path).use { it.copyTo(zip) }
                    zip.closeEntry()
                }
            }
        }
    }

    /**
     * Solid maximum-ratio compression (.tar.xz with LZMA2 preset 8, 32 MiB dict) without .git.
     * Files are sorted by extension and path so similar source files sit adjacent in the LZMA2 dictionary.
     */
    fun exportTarXz(r: Repo, output: OutputStream, skipGit: Boolean = true, onFileProgress: ((Int, Int) -> Unit)? = null) {
        val dir = resolve(r.path)
        require(dir.isDirectory) { "Pasta local ausente para compactação" }
        exportTarXzFromDir(dir, output, skipGit, onFileProgress)
    }

    fun exportTarXzFromDir(
        dir: File,
        output: OutputStream,
        skipGit: Boolean = true,
        onFileProgress: ((Int, Int) -> Unit)? = null
    ) {
        val base = dir.toPath()
        val files = mutableListOf<Pair<String, File>>()
        Files.walk(base).use { paths ->
            paths.filter { p ->
                if (!Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) return@filter false
                if (!skipGit) return@filter true
                val rel = base.relativize(p).toString().replace('\\', '/')
                rel != ".git" && !rel.startsWith(".git/")
            }.forEach { p ->
                val rel = base.relativize(p).toString().replace('\\', '/')
                files.add(rel to p.toFile())
            }
        }
        // Solid grouping by extension maximizes LZMA2 dictionary hit rate for source trees.
        files.sortWith(compareBy({ it.first.substringAfterLast('.', "").lowercase() }, { it.first }))

        val bufferedOut = output.buffered(64 * 1024)
        val xzos = try {
            XZOutputStream(bufferedOut, LZMA2Options(8))
        } catch (_: OutOfMemoryError) {
            XZOutputStream(bufferedOut, LZMA2Options(6))
        }
        xzos.use { xz ->
            TarArchiveOutputStream(xz).use { tar ->
                tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
                tar.setBigNumberMode(TarArchiveOutputStream.BIGNUMBER_POSIX)
                val total = files.size
                val buf = ByteArray(64 * 1024)
                files.forEachIndexed { idx, (rel, file) ->
                    val entry = TarArchiveEntry(file, rel)
                    tar.putArchiveEntry(entry)
                    file.inputStream().buffered(64 * 1024).use { input ->
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            tar.write(buf, 0, n)
                        }
                    }
                    tar.closeArchiveEntry()
                    if (idx % 25 == 0 || idx + 1 == total) {
                        onFileProgress?.invoke(idx + 1, total)
                    }
                }
                tar.finish()
            }
        }
    }
}
