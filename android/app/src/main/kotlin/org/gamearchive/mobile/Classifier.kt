package org.gamearchive.mobile

import java.net.URI
import java.security.MessageDigest
import java.util.Locale

enum class Platform(val label: String) {
    X360("Xbox 360"), SWITCH2("Nintendo Switch 2"), SWITCH("Nintendo Switch"),
    SWITCH_BOTH("Switch 1 e 2"),
    XBOX("Xbox original"), PS5("PlayStation 5"), PS4("PlayStation 4"),
    PS3("PlayStation 3"), PS2("PlayStation 2"), PS1("PlayStation 1"),
    PSP("PSP"), VITA("PS Vita"), WIIU("Wii U"), WII("Wii"),
    GAMECUBE("GameCube"), N64("Nintendo 64"), GBA("Game Boy Advance"),
    SNES("Super Nintendo"), DREAMCAST("Dreamcast"), PC("PC"), MAC("macOS"),
    XONE("Xbox One"), XSERIES("Xbox Series"), NES("Nintendo Entertainment System"),
    GB("Game Boy"), GBC("Game Boy Color"), DS("Nintendo DS"), N3DS("Nintendo 3DS"),
    GENESIS("Mega Drive / Genesis"), SATURN("Sega Saturn"), UNKNOWN("Revisar");

    fun includes(actual: Platform): Boolean = this == actual ||
        (actual == SWITCH_BOTH && (this == SWITCH || this == SWITCH2))
}
enum class Kind(val label: String) {
    RECOMPILER("Recompilador"), EMULATOR("Emulador"), PORT("Port"),
    REWRITER("Reescrita de código"), RUNTIME("Camada de compatibilidade"), TOOL("Ferramenta"), OTHER("Outro"), REVIEW("Revisar")
}
data class Verdict(val platform: Platform, val kind: Kind, val evidence: String)
data class Repo(
    val id: String, val url: String, val title: String, val description: String,
    val hint: String = "", val platform: Platform = Platform.UNKNOWN,
    val kind: Kind = Kind.REVIEW, val evidence: String = "",
    val source: String = "local", val state: String = "catalog",
    val path: String = "", val error: String = "", val reviewed: Boolean = false,
    val route: String = "", val head: String = ""
)
object Classifier {
    val dualSwitch = Regex("""\bswitch\s*(?:1\s*)?(?:and|e|&|/|\+)\s*(?:switch\s*)?2\b""",RegexOption.IGNORE_CASE)
    private val patterns = listOf(
        Platform.SWITCH_BOTH to dualSwitch.pattern,
        Platform.XSERIES to """\b(?:xbox[\s_-]*series(?:[\s_-]*[xs])?)\b""",
        Platform.XONE to """\b(?:xbox[\s_-]*one)\b""",
        Platform.N3DS to """\b(?:nintendo[\s_-]*)?3ds\b""",
        Platform.GBC to """\b(?:gbc|game[\s_-]*boy[\s_-]*color)\b""",
        Platform.SWITCH2 to """\b(?:nintendo\s+)?switch[\s_-]*2\b""",
        Platform.X360 to """\b(?:xbox[\s_-]*360|x[\s_-]*360|xenon(?:recomp)?|rexglue)\b""",
        Platform.PS5 to """\b(?:ps[\s_-]*5|playstation[\s_-]*5)\b""",
        Platform.PS4 to """\b(?:ps[\s_-]*4|playstation[\s_-]*4)\b""",
        Platform.PS3 to """\b(?:ps[\s_-]*3|playstation[\s_-]*3)\b""",
        Platform.PS2 to """\b(?:ps[\s_-]*2|playstation[\s_-]*2)\b""",
        Platform.PS1 to """\b(?:ps[\s_-]*1|psx|playstation[\s_-]*1)\b""",
        Platform.VITA to """\b(?:ps[\s_-]*vita|playstation[\s_-]*vita)\b""",
        Platform.PSP to """\b(?:psp|playstation portable)\b""",
        Platform.WIIU to """\bwii[\s_-]*u\b""",
        Platform.GAMECUBE to """\b(?:gamecube|game[\s_-]*cube|ngc)\b""",
        Platform.N64 to """\b(?:n64|nintendo[\s_-]*64)\b""",
        Platform.GBA to """\b(?:gba|game[\s_-]*boy[\s_-]*advance)\b""",
        Platform.SNES to """\b(?:snes|super[\s_-]*nintendo)\b""",
        Platform.DREAMCAST to """\b(?:dreamcast|sega dc)\b""",
        Platform.SWITCH to """\bnintendo[\s_-]*switch\b|\bswitch[\s_-]*1\b""",
        Platform.XBOX to """\b(?:original[\s_-]*xbox|xbox[\s_-]*original|og[\s_-]*xbox)\b""",
        Platform.WII to """\bnintendo[\s_-]*wii\b|\bwii\b""",
        Platform.GENESIS to """\b(?:mega[\s_-]*drive|(?:sega[\s_-]*)?genesis)\b""",
        Platform.SATURN to """\b(?:sega[\s_-]*saturn|saturn)\b""",
        Platform.NES to """\b(?:nes|nintendo entertainment system)\b""",
        Platform.DS to """\b(?:nintendo[\s_-]*ds|nds)\b""",
        Platform.GB to """\b(?:game[\s_-]*boy|gb)\b"""
    ).map { it.first to Regex(it.second, RegexOption.IGNORE_CASE) }
    fun classify(title: String, description: String, hint: String = ""): Verdict {
        // Catalog origin hints carry more weight than mentions of target platforms.
        val text = "$title $description".replace('_', ' ')
        fun detect(raw: String): Pair<Platform, String>? {
            var remaining = raw
            val found = mutableListOf<Pair<Platform, String>>()
            for ((platform, pattern) in patterns) {
                val match = pattern.find(remaining) ?: continue
                found.add(platform to match.value)
                remaining = remaining.replace(pattern, " ")
            }
            return found.distinctBy { it.first }.singleOrNull()
        }
        val pcHint = Regex("""\b(?:pc(?:_classic)?|windows|ms[\s_-]*dos)\b""", RegexOption.IGNORE_CASE).find(hint)
        val origin = detect(hint) ?: pcHint?.let { Platform.PC to it.value } ?: detect(title) ?: detect(text)
        val t = (text + " " + hint).lowercase(Locale.ROOT).replace("_", " ")
        val kind = when {
            Regex("""\b(?:pc port|game port|native port|port of|recompiled|recompilation of)\b""").containsMatchIn(t) -> Kind.PORT
            Regex("""\b(?:[a-z0-9]*recomp|recompiler|recompilador)\b""").containsMatchIn(t) ||
                (Regex("""\brecompilation\b""").containsMatchIn(t) &&
                 Regex("""\b(?:tool|framework|sdk)\b""").containsMatchIn(t)) -> Kind.RECOMPILER
            Regex("""\b(?:emulator|emulation|emulador|emulating)\b""").containsMatchIn(t) -> Kind.EMULATOR
            Regex("""\b(?:decompiler|decompilation|disassembler|toolchain|tools?|sdk|framework)\b""").containsMatchIn(t) -> Kind.TOOL
            Regex("""\b(?:source port|native port|port of|port for|game port|recompiled)\b""").containsMatchIn(t) -> Kind.PORT
            else -> Kind.REVIEW
        }
        return Verdict(origin?.first ?: Platform.UNKNOWN, kind,
            if (origin != null) "Indício de plataforma: " + origin.second else "Plataforma sem indício único")
    }
}
object RepoUrl {
    private val part = Regex("[A-Za-z0-9_.~-]+")
    const val EDEN = "git.eden-emu.dev"
    val forgejo = setOf(EDEN,"codeberg.org")
    val hosts = setOf("github.com", "gitlab.com") + forgejo
    fun normalize(input: String): String? = try {
        val u = URI(input.trim())
        val host = u.host?.lowercase(Locale.ROOT)
        val parts = u.rawPath.orEmpty().removePrefix("/").trimEnd('/').split('/')
        val validHost = host != null && host.length <= 253 && host.contains('.') &&
            host.split('.').all { it.matches(Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")) } &&
            hosts.none { host.startsWith("$it.") }
        if (u.scheme?.lowercase(Locale.ROOT) != "https" || !validHost ||
            u.userInfo != null || (u.port != -1 && u.port !in 1..65535) || (host in hosts && u.port != -1) || u.query != null || u.fragment != null ||
            parts.isEmpty() || parts.any { !part.matches(it) || it == "." || it == ".." }) null
        else {
            val clean = parts.toMutableList()
            if (host in hosts) clean[clean.lastIndex] = clean.last().removeSuffix(".git")
            if (clean.last() in setOf("", ".", "..") || (host in hosts && clean.size < 2) || ((host == "github.com" || host in forgejo) && clean.size != 2)) null
            else "https://" + host + (if (u.port == -1) "" else ":" + u.port) + "/" + clean.joinToString("/")
        }
    } catch (_: Exception) { null }
    fun gitEndpoint(url: String) = if (URI(url).host in hosts) "$url.git" else url
    fun id(url: String): String = MessageDigest.getInstance("SHA-256")
        .digest((if (URI(url).host in hosts) url.lowercase(Locale.ROOT) else url).toByteArray()).take(12).joinToString("") { "%02x".format(it) }
    fun name(url: String): String = url.substringAfterLast('/').take(80)
}