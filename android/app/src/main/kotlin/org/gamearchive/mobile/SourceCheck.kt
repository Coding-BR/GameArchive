package org.gamearchive.mobile

enum class Grade(val label: String) {
    SOURCE("Indícios de fonte e build"), PARTIAL("Em desenvolvimento"), BINARY("Só binários ou APK"),
    UNCERTAIN("Revisar conteúdo"), UNCHECKED("Sem verificação")
}
data class Check(val grade: Grade, val detail: String, val checked: Long = 0, val tree: String = "")
data class Entry(val path: String, val size: Long = -1, val sha: String = "")
object SourceCheck {
    private val source = setOf("cpp","c","cc","cxx","rs","kt","java","cs","go","zig","swift","m","mm","d","asm","s","nim","pas","py","ts","js","lua","dart")
    private val native = setOf("cpp","c","cc","cxx","rs","cs","go","zig","d","asm","s","nim","pas")
    private val binary = setOf("apk","apks","xapk","aab","exe","dll","so","ipa","aar","dmg","appimage")
    private val exclude = setOf("vendor","thirdparty","third_party","3rdparty","node_modules","external","deps","examples","samples","tests","test","generated","build","dist","tools","scripts","docs","libdeps","dependencies","gradle","dev-archive","archive","vendored","submodules","third-party")
    private val recipes = setOf("cmakelists.txt","makefile","meson.build","cargo.toml","build.gradle.kts","build.gradle","build.zig","go.mod","pom.xml","premake5.lua","sconstruct","package.json","pyproject.toml","configure.ac","pubspec.yaml","workspace","build.bazel","xmake.lua")
    fun advertisedPartial(text: String) = Regex("""\b(w\.?i\.?p|work[- ]in[- ]progress|incomplete|proof of concept|early prototype|em desenvolvimento|is being built)\b""",RegexOption.IGNORE_CASE).containsMatchIn(text)
    fun contentLooksReal(sample: String, recipe: Boolean): Boolean {
        if ('\u0000' in sample || sample.startsWith("version https://git-lfs.github.com/spec/")) return false
        val text = sample.lineSequence().map { it.trim() }.filter { it.isNotBlank() &&
            !it.startsWith("//") && !it.startsWith("/*") && !it.startsWith("*") }.take(500).joinToString("\n")
        return if (recipe) text.length >= 30 &&
            Regex("""(?i)\b(project|cmake_minimum_required|add_executable|add_library|add_subdirectory|include|workspace|package|dependencies|target|build|plugins|sources|src|module|all)\b""").containsMatchIn(text)
        else text.length >= 120 && Regex("""\b(fn|func|void|int|using|return|class|struct|namespace|public|const|static|auto|bool|proc|import|include|let|var)\b""").containsMatchIn(text)
    }
    fun inspect(entries: List<Entry>, incomplete: Boolean = false, recomp: Boolean = false,
                description: String = "", read: ((Entry) -> String)? = null): Check {
        if (incomplete) return Check(Grade.UNCERTAIN,"Listagem incompleta. Verifique o clone.")
        val files = entries.filter { it.size != 0L }
        fun ext(it: Entry) = it.path.substringAfterLast('.', "").lowercase()
        val bins = files.count { ext(it) in binary }
        val owned = files.filter { it.path.lowercase().split('/').dropLast(1).none(exclude::contains) }
        val code = owned.filter { ext(it) in source && (it.size < 0 || it.size >= 160) }
        val build = owned.sortedBy { it.path.length }.firstOrNull {
            it.path.substringAfterLast('/').lowercase() in recipes || ext(it) in setOf("csproj","vcxproj","sln","fsproj")
        }
        val license = files.any { !it.path.contains("/") && it.path.substringBefore('.').lowercase() in setOf("license","licence","copying","unlicense") }
        val modules = files.any { it.path == ".gitmodules" }
        val substantial = code.filter { (it.size < 0 || it.size >= 400) && (!recomp || ext(it) in native) }
        val grade = when {
            bins > 0 && files.none { ext(it) in source } -> Grade.BINARY
            substantial.size >= 3 && build != null && license -> when {
                advertisedPartial(description) -> Grade.PARTIAL
                else -> Grade.SOURCE
            }
            else -> Grade.UNCERTAIN
        }
        val detail = listOfNotNull("Fontes próprias aparentes ${code.size}", "binários $bins",
            build?.path?.take(100) ?: "sem receita de build reconhecida",
            if (license) "arquivo de licença presente" else "licença não localizada na raiz",
            if (modules) "submódulos externos" else null,
            code.firstOrNull()?.path?.take(100)).joinToString(" · ")
        if (read != null && grade in setOf(Grade.SOURCE,Grade.PARTIAL)) {
            val sample = substantial.filter { it.size in 400..262144 }.maxByOrNull { it.size }
            if (sample == null || build == null || build.size !in 30..262144 ||
                !contentLooksReal(read(sample),false) || !contentLooksReal(read(build),true))
                return Check(Grade.UNCERTAIN, "Amostra inconclusiva · $detail")
            return Check(grade, "$detail · amostra de código e build conferida")
        }
        return Check(grade,detail)
    }
    fun matches(r: Repo, platform: Platform): Boolean {
        val text = (r.title + " " + r.description + " " + r.hint).lowercase()
        return r.platform == platform && Regex("""recomp|rexglue|static binary translat""").containsMatchIn(text) &&
            !Regex("""\b(?:decompilation only|no source|binary only|apk only|closed source)\b""").containsMatchIn(text)
    }
}
