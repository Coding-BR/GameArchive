package org.gamearchive.mobile

import org.junit.Assert.*
import org.junit.Test

class EdenTest {
    private val sha = "e".repeat(40)
    @Test fun completeOnlyAfterAllDistinctEntries() {
        val tree = PagedTree()
        for (i in 0..6) {
            val names = (i*1000 until minOf((i+1)*1000,6086)).map { "path/$it" }
            tree.accept(sha,names,6086,true)
            assertEquals(i == 6,tree.complete)
        }
        assertEquals(sha,tree.revision)
    }
    @Test fun rejectsMixedAndRepeatedPages() {
        val t = PagedTree()
        t.accept(sha,listOf("a"),2,true)
        assertThrows(IllegalArgumentException::class.java) { t.accept("f".repeat(40),listOf("b"),2,false) }
        assertThrows(IllegalArgumentException::class.java) { t.accept(sha,listOf("a"),2,true) }
        assertFalse(t.complete)
    }
    @Test fun githubTreeWithoutCount() {
        val tree = PagedTree()
        tree.accept(sha,listOf("a"),-1,false)
        assertTrue(tree.complete)
        val incomplete = PagedTree()
        incomplete.accept(sha,listOf("a"),-1,true)
        assertFalse(incomplete.complete)
    }
    @Test fun prefersAndroidRecipeOverShorterDesktopPath() {
        val files = listOf("linux/host/CMakeLists.txt","android/host/CMakeLists.txt",
            "android/app/src/main/AndroidManifest.xml","src/a.cpp","src/b.cpp","src/c.cpp")
        val result = SourceCheck.inspect(files.map { Entry(it,800) },recomp=true)
        assertEquals(Grade.SOURCE,result.grade)
        assertTrue(result.detail.contains("android/host/CMakeLists.txt"))
    }
    @Test fun discoversDualGenerationProjectWithUnrelatedName() {
        val r = Repo("id","https://git.eden-emu.dev/a/fruit","fruit",
            "Android compatibility layer for Switch 1 and 2 titles")
        val files = listOf(Entry("android/app/build.gradle"),Entry("src/nvn/hle.c"))
        val result = requireNotNull(Signals.infer(r,"Native ARM64 execution on Android via Vulkan",files,Platform.X360))
        assertEquals(Kind.RUNTIME,result.kind)
        assertEquals(Route.SWITCH_ANDROID.name,result.route)
        assertTrue(Platform.SWITCH.includes(result.platform))
        assertTrue(Platform.SWITCH2.includes(result.platform))
        assertFalse(Platform.SWITCH2.includes(Platform.SWITCH))
        assertFalse(Platform.X360.includes(result.platform))
        assertTrue(Signals.switchPriority(r)>Signals.switchPriority(r.copy(description="native")))
        assertEquals(r.url,RepoUrl.normalize(r.url+".git"))
        assertEquals(r.url+".git",RepoUrl.gitEndpoint(r.url))
        assertNull(Signals.infer(r,"Android ARM64",listOf(Entry("app.apk")),Platform.X360))
    }
}
