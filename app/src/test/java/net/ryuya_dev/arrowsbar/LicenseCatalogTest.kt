package net.ryuya_dev.arrowsbar

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class LicenseCatalogTest {
    private val app = listOf(File("."), File("app")).first { it.resolve("src/main/assets/legal").isDirectory }
        .canonicalFile
    private val assets = app.resolve("src/main/assets")
    private fun read(path: String) = assets.resolve(path).readText()

    @Test
    fun listLoadsOnlyMetadataAndDetailExpandsSharedTextOnce() {
        val reads = mutableListOf<String>()
        val entries = parseLicenses("app", "notices") { path ->
            reads.add(path)
            read(path)
        }
        assertEquals(listOf("legal/libraries.json"), reads)
        val apache = read("legal/APACHE-2.0.txt")
        val files = assets.resolve("legal").listFiles()!!
        assertEquals(1, files.count { "Version 2.0, January 2004" in it.readText() })
        for (entry in entries) {
            val detail = entry.load(::read)
            assertTrue(entry.id, detail.body.isNotBlank())
            assertFalse(entry.id, "{{" in detail.body)
            if ("Apache" in entry.license) {
                assertTrue(entry.id, apache in detail.body)
                assertEquals(entry.id, detail.body.indexOf(apache), detail.body.lastIndexOf(apache))
            }
            if (entry.reference) assertTrue(detail.notice.contains(entry.id))
            when (entry.id) {
                "org.luckypray:dexkit" -> assertTrue(detail.body.contains("GNU LESSER GENERAL PUBLIC LICENSE"))
                "org.jetbrains.kotlin:kotlin-stdlib" -> assertTrue(detail.body.contains("Boost Software License"))
                "dev.rikka.ndk.thirdparty:cxx" -> assertTrue(detail.body.contains("LLVM Exceptions"))
                "dev.ryuya.xposedkit:xposed-runtime-kit" -> assertTrue(detail.body.startsWith("MIT License"))
            }
        }
    }

    @Test
    fun releaseCoordinatesAndNoticesMatchBuildScripts() {
        val module = app.resolve("build.gradle.kts").readText()
        val root = app.parentFile.resolve("build.gradle.kts").readText()
        val entries = parseLicenses("app", "notices", ::read)
        val versions = entries.associate { it.id to it.version }
        assertEquals(entries.size, versions.size)
        val coordinates = Regex("""(?:implementation|compileOnly)\("([^"]+):([^":]+)"\)""")
            .findAll(module).associate { it.groupValues[1] to it.groupValues[2] }
        assertTrue(coordinates.isNotEmpty())
        for ((id, version) in coordinates) assertEquals(id, version, versions[id])
        val kotlin = Regex("""id\("org.jetbrains.kotlin.android"\) version "([^"]+)"""")
            .find(root)!!.groupValues[1]
        assertEquals(kotlin, versions["org.jetbrains.kotlin:kotlin-stdlib"])
        assertEquals("2.5.0", kotlin)
        assertEquals("2.3.1", coordinates["org.luckypray:dexkit"])
        assertEquals("0.2.2", coordinates["dev.ryuya.xposedkit:xposed-runtime-kit"])
        assertEquals(Regex("""versionName\s*=\s*"([^"]+)"""").find(module)!!.groupValues[1], versions["project"])
        val notices = read("legal/THIRD-PARTY-NOTICES.txt")
        val expected = entries.filter { ':' in it.id && !it.reference }.map { it.id + ":" + it.version }
        val coordinate = Regex("""[\w.-]+:[\w.-]+:[\w.-]+""")
        assertEquals(expected.sorted(), notices.lines().filter(coordinate::matches).sorted())
        assertTrue(notices.contains("Artifact: io.github.libxposed:api:" + versions["io.github.libxposed:api"]))
    }
}
