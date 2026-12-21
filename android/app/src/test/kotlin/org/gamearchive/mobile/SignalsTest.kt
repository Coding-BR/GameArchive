package org.gamearchive.mobile

import org.junit.Assert.*
import org.junit.Test

class SignalsTest {
    private val unknown = Repo("1","https://github.com/demo/abc","abc","")
    private fun match(doc: String,vararg files: String) =
        Signals.infer(unknown,doc,files.map { Entry(it) },Platform.X360)

    @Test fun detectsSwitchWithoutMetadata() {
        val r = match("Switch 1 games running natively on Android with ARM64 code rewritten",
            "android/app/src/main/AndroidManifest.xml","dm/gfx/nvn/hle_nvn.c")
        assertEquals(Platform.SWITCH,r?.platform)
        assertEquals(Kind.REWRITER,r?.kind)
        assertEquals(Route.SWITCH_ANDROID.name,r?.route)
        assertNull(match("Switch 1 games running natively on Android ARM64","android/app.apk"))
    }

    @Test fun distinguishesRuntimeFromRecompiler() {
        val doc = "macOS ARM64 games on Android, Mach-O, Darwin and Vulkan"
        val r = match(doc,"android-app/build.gradle.kts","runtime/loader/macho_mapper.cpp")
        assertEquals(Kind.RUNTIME,r?.kind)
        assertEquals(Platform.MAC,r?.platform)
        assertNull(match(doc,"android-app/main.cpp","third_party/macho_mapper.cpp"))
    }

    @Test fun demandsGameEvidence() {
        val tech = "Apple Silicon, x86-64 lifted ahead of time into ARM64"
        val paths = arrayOf("app/macOS/Launcher.swift","crates/hle/src/xmem.rs","src/recomp.rs")
        assertEquals(Route.APPLE_CANDIDATE.name,match(tech,*paths)?.route)
        assertEquals(Route.GTA_MAC.name,match("GTA VI on $tech",*paths)?.route)
        assertEquals(Route.GTA_MAC.name,match("Grand Theft Auto 6 on $tech",*paths)?.route)
        assertNull(match("GTA VI on $tech","tools/build.sh","trailer.mp4"))
        assertNull(match("GTA V on $tech","src/loader.swift","src/recomp.rs"))
    }

    @Test fun derivesNewLeadsOnlyFromGithubProjectLinks() {
        val md = "https://github.com/author/self https://github.com/demo/project.git " +
            "https://github.com/DEMO/PROJECT/tree/main https://bad.github.com/other/repo " +
            "https://github.com/topics/gaming https://github.com/a/../b"
        assertEquals(listOf("demo/project"),Signals.related(md,"author/self"))
    }

    @Test fun infersFromTreeWithoutTitleOrDocumentation() {
        val android = "app/src/main/AndroidManifest.xml"
        assertEquals(Platform.MAC, match("",android,"rt/macho_mapper.cpp","rt/metal/shader.cpp")?.platform)
        assertEquals(Route.SWITCH_ANDROID.name,match("",android,"src/nso_loader.c","gpu/nvn.cpp")?.route)
        assertEquals(Platform.X360,match("","cmake/rexglue.cmake","src/ppc_context.h")?.platform)
        assertNull(match("",android,"rt/metal/shader.cpp"))
    }
    @Test fun detectsDependencyEvenWithoutSearchTerm() {
        assertEquals(Platform.X360,match("A game based on ReXGlue","cmake/rexglue.cmake")?.platform)
        assertNull(match("Xbox 360 controller","docs/xex_loader.cpp"))
    }
}
