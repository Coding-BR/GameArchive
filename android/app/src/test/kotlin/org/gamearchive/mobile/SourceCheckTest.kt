package org.gamearchive.mobile

import org.junit.Assert.*
import org.junit.Test

class SourceCheckTest {
    private val app = listOf(Entry("app.apk",456789),Entry("README.md",50))
    private val files = (1..3).map { Entry("src/$it.cpp",1000) } +
        listOf(Entry("CMakeLists.txt",500),Entry("LICENSE.md",300))
    @Test fun rejectsBinaryOnly() {
        assertEquals(Grade.BINARY,SourceCheck.inspect(app).grade)
        assertEquals(Grade.UNCERTAIN,SourceCheck.inspect(app,true).grade)
    }
    @Test fun requiresImplementationAndBuildAndLicense() {
        assertEquals(Grade.SOURCE, SourceCheck.inspect(files).grade)
        assertEquals(Grade.UNCERTAIN, SourceCheck.inspect(files.dropLast(1)).grade)
        assertEquals(Grade.UNCERTAIN, SourceCheck.inspect(files.filterNot { it.path.endsWith(".txt") }).grade)
        assertEquals(Grade.UNCERTAIN, SourceCheck.inspect(files.map { it.copy(path="vendor/"+it.path) }+files.takeLast(2)).grade)
    }
    @Test fun recognizesPartialAndFakeContents() {
        assertTrue(SourceCheck.advertisedPartial("W.I.P. project"))
        assertEquals(Grade.PARTIAL,SourceCheck.inspect(files,description="Work in progress").grade)
        assertEquals(Grade.UNCERTAIN,SourceCheck.inspect(files,read={ "placeholder" }).grade)
        assertEquals(Grade.SOURCE, SourceCheck.inspect(files,read={
            if(it.path.endsWith(".txt")) "cmake_minimum_required(VERSION 3.20)" else "int example() { return 0; }".repeat(8)
        }).grade)
    }
    @Test fun ignoresAndroidWrapperAndWrongPlatform() {
        val wrapper = files.map { it.copy(path=it.path.replace(".cpp",".kt")) }
        assertEquals(Grade.UNCERTAIN,SourceCheck.inspect(app+wrapper,recomp=true).grade)
        val r = Repo("x","https://github.com/a/b","Xbox 360 Recompiler","",platform=Platform.X360)
        assertTrue(SourceCheck.matches(r,Platform.X360))
        assertFalse(SourceCheck.matches(r,Platform.SWITCH))
        assertFalse(SourceCheck.matches(r.copy(description="APK only"),Platform.X360))
    }
}
