package org.gamearchive.mobile

import org.junit.Assert.*
import org.junit.Test

class ClassifierTest {
    @Test fun distinguishesConsoles() {
        val cases = mapOf(
            "Xbox 360 static recompiler" to Platform.X360,
            "Nintendo Switch 2 recompiler" to Platform.SWITCH2,
            "Nintendo Switch recompiler" to Platform.SWITCH,
            "Wii U emulator" to Platform.WIIU,
            "Wii emulator" to Platform.WII,
            "PS Vita emulator" to Platform.VITA,
            "PlayStation 2 emulator" to Platform.PS2,
            "GameCube emulator" to Platform.GAMECUBE
        )
        for ((name, expected) in cases) assertEquals(name, expected, Classifier.classify(name, "").platform)
    }
    @Test fun favorsOriginHint() {
        val v = Classifier.classify("Xbox 360 recompiler for Nintendo Switch", "", "Xbox 360")
        assertEquals(Platform.X360, v.platform)
        assertEquals(Kind.RECOMPILER, v.kind)
    }
    @Test fun unknownIsNotGuessed() {
        assertEquals(Platform.UNKNOWN, Classifier.classify("Project Atlas", "A graphics library").platform)
        assertEquals(Platform.UNKNOWN, Classifier.classify("Xbox 360 and PS3", "").platform)
    }
    @Test fun distinguishesToolsFromPorts() {
        assertEquals(Kind.RECOMPILER, Classifier.classify("XenonRecomp", "Xbox 360 recompiler").kind)
        assertEquals(Kind.PORT, Classifier.classify("Sonic Adventure Recompiled", "Dreamcast game").kind)
        assertEquals(Platform.GBC, Classifier.classify("Game Boy Color emulator", "").platform)
        assertEquals(Platform.N3DS, Classifier.classify("Nintendo 3DS emulator", "").platform)
    }
    @Test fun acceptsPublicHttpsGitEndpoints() {
        for (s in listOf("https://git.example.org/team/project.git","https://example.org:8443/group/team/repo",
            "https://git.sr.ht/project.git","https://gitlab.com/group/subgroup/repo")) {
            assertEquals(s,RepoUrl.normalize(s))
        }
        assertEquals("https://github.com/a/b.git",RepoUrl.gitEndpoint("https://github.com/a/b"))
    }
    @Test fun restrictsUrls() {
        assertEquals("https://github.com/example/project", RepoUrl.normalize("https://github.com/example/project.git"))
        for (url in listOf("http://github.com/a/b", "https://github.com.evil/a/b",
            "https://user@github.com/a/b", "https://github.com/a/../b", "file:///tmp/a"))
            assertNull(url, RepoUrl.normalize(url))
    }
}
