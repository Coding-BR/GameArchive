package org.gamearchive.mobile

/** A search profile is a lead. Classification uses the project's own evidence. */
enum class Route(val label: String, val references: List<String>,val searches: List<String>) {
    GTA_MAC("GTA VI → macOS", listOf("Deya012/VIvid","BareMetalVI/BareMetalVI"),
        listOf("\"GTA VI\" \"Apple Silicon\"", "\"GTA 6\" Metal ARM64", "\"RAGE\" \"Metal\" \"Xbox Series\"", "\"x86-64\" \"lifted\" \"Metal\"")),
    MAC_ANDROID("macOS → Android",listOf("K1rAQu/Machlator"),
        listOf("\"Mach-O\" Vulkan Android", "\"Apple silicon\" Android \"Metal\" games", "\"Darwin\" \"SPIR-V\" Android")),
    SWITCH_ANDROID("Switch → Android", listOf("igawa6/peanuts-native"),
        listOf("\"Nintendo Switch\" \"rewritten\" Android", "\"NVN\" Vulkan Android ARM64", "\"Switch 1\" native Android")),
    APPLE_CANDIDATE("Apple Silicon · jogo a confirmar",emptyList(),emptyList());
    companion object {
        val monitors = entries.filter { it.searches.isNotEmpty() }
        fun labelOf(name: String) = entries.firstOrNull { it.name == name }?.label
        fun folderOf(name: String): String = when (name) {
            GTA_MAC.name -> "GTA VI para macOS"
            MAC_ANDROID.name -> "macOS para Android"
            SWITCH_ANDROID.name -> "Switch para Android"
            APPLE_CANDIDATE.name -> "Apple Silicon - a confirmar"
            else -> ""
        }
    }
}

object Signals {
    private val links = Regex("""https://github\.com/([A-Za-z0-9-]+/[A-Za-z0-9_.-]+)(?=[/#?)\s>"]|$)""",RegexOption.IGNORE_CASE)
    fun related(readme: String, self: String): List<String> =
        links.findAll(readme).map { it.groupValues[1].removeSuffix(".git") }
            .filter { it.length <= 150 && !it.equals(self,true) &&
                RepoUrl.normalize("https://github.com/$it") != null &&
                it.substringBefore('/').lowercase() !in setOf("topics","orgs","features","sponsors","search") }
            .distinctBy { it.lowercase() }.take(16).toList()

    private val gta = Regex("""\b(?:gta|grand theft auto)[\s_-]*(?:vi|6)\b""")
    fun switchPriority(r: Repo): Int {
        val summary = (r.title+" "+r.description+" "+r.hint).lowercase()
        val android = "android" in summary
        val switch = "switch" in summary || "nx2" in summary
        return when {
            android && switch && ("compatibility" in summary || "native" in summary) -> 4
            android && switch -> 3
            android || switch -> 2
            "native" in summary -> 1
            else -> 0
        }
    }
    fun infer(r: Repo, readme: String, files: List<Entry>, primary: Platform): Repo? {
        val meta = (r.title+" "+r.description+" "+r.hint).lowercase()
        val doc = readme.take(16000).lowercase()
        val intro = meta+" "+doc.take(2300)
        val text = meta+" "+doc
        val paths = files.asSequence().map { it.path.lowercase() }
            .filterNot { it.startsWith("docs/") || it.startsWith("tests/") || it.contains("third_party/") }
            .toList()
        fun path(pattern: String): Boolean {
            val re = Regex(pattern)
            return paths.any(re::containsMatchIn)
        }
        fun tagged(route: Route?, platform: Platform, kind: Kind, why: String) =
            r.copy(route=route?.name.orEmpty(),platform=platform,kind=kind,evidence=why)
        val android = path("""(^|/)(android[^/]*|androidmanifest\.xml)(/|$)""")
        val apple = "apple silicon" in intro || "macos" in intro || "mac os" in intro
        val macBuild = path("""(^|/)(macos[^/]*|[^/]+\.metal|[^/]+\.swift|[^/]+\.mm|[^/]+\.xcodeproj)(/|$)""")
        val translation = path("""(recomp|/xmem|/xbox|/x64|/lift|/hle/|/x86|/jit/)""")
        val androidProject = android && path("""(androidmanifest\.xml|/build\.gradle(\.kts)?|/jni[_/])""")
        val target = "android" in intro && android
        val mach = path("""(^|/)(mach[_-]?o|dyld|darwin)[^/]*\.(cpp|cc|c|rs|h|hpp|mm)$""")
        val switch = path("""(^|/)(nvn|nso|nro|hle_nvn|tegra|nxloader)[^/]*(/|$)""")
        val appleGraphics = path("""/(metal|air[_/]|appkit|coreaudio|foundation)""")
        val switchGraphics = path("""/(nvn|hle_nvn|tegra)""")
        val switchLoader = path("""/(nso|nro|nxloader|nxlaunch|nsp_|xci_)""")
        val arm = "arm64" in text || "aarch64" in text
        val game = gta.containsMatchIn(intro)
        val technique = Regex("""recompil|ahead of time|lifted|static translation|\baot\b|binary translat""").containsMatchIn(text)
        return when {
            mach && ((target && apple && arm && ("mach-o" in text || "darwin" in text)) ||
                (androidProject && appleGraphics && path("""/(macho|mach_o|dyld)[^/]*(loader|parser|mapper)"""))) ->
                tagged(Route.MAC_ANDROID,Platform.MAC,Kind.RUNTIME,"Projeto Android com componentes Mach-O e APIs Apple")
            target && switch && Classifier.dualSwitch.containsMatchIn(intro) &&
                (arm || "vulkan" in text) && ("compatibility layer" in intro || "nativ" in intro) ->
                tagged(Route.SWITCH_ANDROID, Platform.SWITCH_BOTH, Kind.RUNTIME,
                    "Suporte declarado a Switch 1 e 2 no Android, com componentes de execução nativa")
            target && switch && ("nintendo switch" in text || "switch 1" in text || "switch 2" in text) &&
                (arm || "vulkan" in text) && Regex("""rewrit|rewrot|nativ|recompil|translat""").containsMatchIn(intro) -> {
                val p = if (Regex("""\bswitch[\s_-]*2\b""").containsMatchIn(intro) && "switch 1" !in intro) Platform.SWITCH2 else Platform.SWITCH
                tagged(Route.SWITCH_ANDROID,p,if ("rewrit" in text || "rewrot" in text) Kind.REWRITER else Kind.RUNTIME,
                    "Android, componentes de Switch e execução nativa ou tradução")
            }
            androidProject && switchGraphics && switchLoader && switch ->
                tagged(Route.SWITCH_ANDROID,Platform.UNKNOWN,Kind.REVIEW,
                    "Projeto Android com carregador e gráficos de Switch. Geração a confirmar.")
            apple && macBuild && translation && game && (technique || "nativ" in intro) ->
                tagged(Route.GTA_MAC,if ("xbox series" in text) Platform.XSERIES else Platform.UNKNOWN,
                    if (technique) Kind.PORT else Kind.RUNTIME,
                    "GTA VI citado pelo projeto, destino macOS e componentes de tradução. Execução não testada.")
            apple && macBuild && translation && !game && technique && "x86" in text &&
                ("xmem" in text || path("""/xmem""")) ->
                tagged(Route.APPLE_CANDIDATE,Platform.UNKNOWN,Kind.REVIEW,
                    "Apple Silicon, tradução x86 e XMem. Identidade do jogo não confirmada.")
            primary == Platform.X360 && path("""(xenonrecomp|rexglue|xex_loader)""") &&
                path("""(ppc_recomp|ppc_context|xex\.toml|/ppc/|xbox360|/xex/)""") ->
                tagged(null,Platform.X360,Kind.PORT,"Dependência de recompilação e componentes PowerPC ou XEX na árvore")
            primary == Platform.X360 && ("xbox 360" in text || "xenonrecomp" in text || "rexglue" in text) &&
                path("""(xenonrecomp|rexglue|xbox360|xex_loader|ppc_recomp|xenon/|/xex\.)""") ->
                tagged(null,Platform.X360,if ("recompiler" in intro) Kind.RECOMPILER else Kind.PORT,
                    "Componentes Xbox 360 encontrados no código e no README")
            else -> null
        }
    }
}
