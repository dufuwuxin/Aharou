package com.aharou.feature.agent.domain.skill.market

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 检索型源（skills.sh 这类）：只有关键词接口、没有「列全部」的入口，
 * 所以源的地址拼装与响应解析都要锁住，改坏了会直接表现为「搜不到东西」。
 */
class SkillMarketSourceTest {

    private val json = Json { ignoreUnknownKeys = true }

    private fun sha256(bytes: ByteArray): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") {
            "%02x".format(it.toInt() and 0xff)
        }

    private val skillsSh = SkillMarketSourceDef(
        kind = "search",
        searchUrl = "https://skills.sh/api/search?q={q}"
    )

    @Test
    fun searchSource_isRecognized() {
        assertTrue(skillsSh.isSearch)
        assertTrue(!skillsSh.isDirectory)
    }

    @Test
    fun searchUrlFor_fillsTrimmedKeyword() {
        assertEquals("https://skills.sh/api/search?q=pdf", skillsSh.searchUrlFor("  pdf  "))
    }

    @Test
    fun searchUrlFor_escapesKeyword() {
        assertEquals("https://skills.sh/api/search?q=a+b%26c", skillsSh.searchUrlFor("a b&c"))
    }

    @Test
    fun searchUrlFor_rejectsBlankKeywordAndMissingEndpoint() {
        assertNull(skillsSh.searchUrlFor("   "))
        assertNull(SkillMarketSourceDef(kind = "search").searchUrlFor("pdf"))
    }

    @Test
    fun directorySourceRetainsPinnedRepositoryLicenseMetadata() {
        val source = json.decodeFromString<SkillMarketSourceDef>("""
            {"kind":"directory","repo":"android/skills","branch":"bf68e2d66a992a1e6aeb7e9263293cc23fcbf475","path":"","license":"Apache-2.0","licenseFile":"LICENSE.txt","licenseSha256":"58d1e17ffe5109a7ae296caafcadfdbe6a7d176f0bc4ab01e12a689b0499d8bd"}
        """.trimIndent())

        assertTrue(source.isDirectory)
        assertEquals("android/skills", source.repo)
        assertEquals("bf68e2d66a992a1e6aeb7e9263293cc23fcbf475", source.branch)
        assertEquals("Apache-2.0", source.license)
        assertEquals("LICENSE.txt", source.licenseFile)
        assertEquals("58d1e17ffe5109a7ae296caafcadfdbe6a7d176f0bc4ab01e12a689b0499d8bd", source.licenseSha256)
    }

    @Test
    fun androidOfficialSourceUsesOnlyPinnedDevelopmentSkillDirectories() {
        assertEquals(setOf(
            "camerax", "edge-to-edge", "jetpack-compose-performance",
            "migrate-xml-views-to-jetpack-compose", "navigation-3", "testing-setup", "wear-compose-m3",
        ), ANDROID_OFFICIAL_DEV_SKILL_DIRS)
    }

    @Test
    fun sourceLicenseIsPackagedWithoutReplacingSkillLicenseFile() {
        val sharedLicense = "Apache License".toByteArray()
        val skillLicense = "Skill-specific license".toByteArray()

        val packaged = withSourceLicense(
            listOf("SKILL.md" to byteArrayOf(1), "LICENSE.txt" to skillLicense),
            "LICENSE.txt",
            sha256(sharedLicense),
            sharedLicense
        )!!.toMap()

        assertEquals("Skill-specific license", packaged.getValue("LICENSE.txt").decodeToString())
        assertEquals("Apache License", packaged.getValue("ANDROID-SKILLS-LICENSE.txt").decodeToString())
    }

    @Test
    fun sourceLicenseProvidesExpectedFilenameWhenSkillDoesNotHaveOne() {
        val license = "Apache License".toByteArray()

        val packaged = withSourceLicense(
            listOf("SKILL.md" to byteArrayOf(1)),
            "LICENSE.txt",
            sha256(license),
            license
        )!!.toMap()

        assertEquals("Apache License", packaged.getValue("LICENSE.txt").decodeToString())
        assertEquals("Apache License", packaged.getValue("ANDROID-SKILLS-LICENSE.txt").decodeToString())
    }

    @Test
    fun sourceLicenseRejectsEmptyBytesAndAvoidsGeneratedPathCollision() {
        val existing = listOf("ANDROID-SKILLS-LICENSE.txt" to "user file".toByteArray())

        assertNull(withSourceLicense(emptyList(), "LICENSE.txt", sha256("Apache License".toByteArray()), byteArrayOf()))
        val packaged = withSourceLicense(
            existing,
            "LICENSE.txt",
            sha256("Apache License".toByteArray()),
            "Apache License".toByteArray()
        )!!.toMap()
        assertNull(withSourceLicense(existing, "LICENSE.txt", "0".repeat(64), "Apache License".toByteArray()))

        assertEquals("user file", packaged.getValue("ANDROID-SKILLS-LICENSE.txt").decodeToString())
        assertEquals("Apache License", packaged.getValue("ANDROID-SKILLS-LICENSE-2.txt").decodeToString())
        assertEquals("Apache License", packaged.getValue("LICENSE.txt").decodeToString())
    }

    @Test
    fun parsesSkillsShResponse() {
        val body = """
            {"query":"pdf","searchType":"fuzzy","searchVersion":"algolia","skills":[
              {"id":"anthropics/skills/pdf","source":"anthropics/skills","skillId":"pdf","name":"pdf","installs":202784},
              {"id":"openai/skills/pdf","source":"openai/skills","skillId":"pdf","name":"pdf","installs":12848}
            ],"count":2}
        """.trimIndent()
        val parsed = json.decodeFromString<SkillSearchResponse>(body)
        assertEquals(2, parsed.skills.size)
        assertEquals("anthropics/skills", parsed.skills[0].source)
        assertEquals("pdf", parsed.skills[0].skillId)
        assertEquals(202784L, parsed.skills[0].installs)
    }

    @Test
    fun parsesResponseWithMissingFields() {
        // 接口字段缺失时不能整段炸掉，缺的那条由上层按空值过滤
        val parsed = json.decodeFromString<SkillSearchResponse>("""{"skills":[{"source":"a/b"}]}""")
        assertEquals(1, parsed.skills.size)
        assertEquals("", parsed.skills[0].skillId)
    }
}
