package com.caye.commithelper.commitlint

import com.caye.commithelper.template.DefaultTemplates
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class CommitlintConfigLoaderTest {

    private val types = DefaultTemplates.DEFAULT_TYPES

    @Test
    fun `falls back to configured commit types when no config exists`(@TempDir dir: File) {
        val config = CommitlintConfigLoader.load(dir, types)
        assertFalse(config.fromFile)
        assertNull(config.warning)
        assertTrue(config.typeEnum!!.containsAll(listOf("feat", "fix")))
        assertEquals(72, config.rules["subject-max-length"]!!.intValue(0))
        assertNotNull(config.rules["subject-empty"])
        assertNotNull(config.rules["subject-full-stop"])
        assertNotNull(config.rules["body-max-line-length"])
    }

    @Test
    fun `reads json rules and scope enum values`(@TempDir dir: File) {
        File(dir, ".commitlintrc.json").writeText(
            "{\"rules\":{\"type-enum\":[2,\"always\",[\"feat\",\"fix\"]]," +
                "\"scope-enum\":[2,\"always\",[\"api\",\"ui\"]]}}",
        )
        val config = CommitlintConfigLoader.load(dir, types)
        assertTrue(config.fromFile)
        assertEquals(listOf("feat", "fix"), config.typeEnum)
        assertEquals(listOf("api", "ui"), config.scopeEnum)
    }

    @Test
    fun `supports the config-conventional preset in extends`(@TempDir dir: File) {
        File(dir, ".commitlintrc").writeText(
            "{\"extends\":[\"@commitlint/config-conventional\"]," +
                "\"rules\":{\"subject-max-length\":[2,\"always\",50]}}",
        )
        val config = CommitlintConfigLoader.load(dir, types)
        assertTrue(config.fromFile)
        assertNull(config.warning)
        assertTrue(config.typeEnum!!.contains("feat"))
        assertTrue(config.rules.containsKey("header-max-length"))
        assertEquals(50, config.rules["subject-max-length"]!!.intValue(0))
        assertEquals(100, config.rules["body-max-line-length"]!!.intValue(0))
    }

    @Test
    fun `unknown extends are ignored and reported`(@TempDir dir: File) {
        File(dir, ".commitlintrc.json").writeText(
            "{\"extends\":[\"@commitlint/config-conventional\",\"my-custom-preset\"]}",
        )
        val config = CommitlintConfigLoader.load(dir, types)
        assertTrue(config.warning!!.contains("my-custom-preset"))
        assertTrue(config.typeEnum!!.contains("feat"), "the known preset must still be applied")
    }

    @Test
    fun `invalid json falls back to plugin settings with a warning`(@TempDir dir: File) {
        File(dir, ".commitlintrc.json").writeText("{ this is not json")
        val config = CommitlintConfigLoader.load(dir, types)
        assertNotNull(config.warning)
        assertFalse(config.fromFile)
        assertTrue(config.typeEnum!!.contains("feat"))
    }

    @Test
    fun `reads a yaml config with block sequences`(@TempDir dir: File) {
        File(dir, ".commitlintrc.yaml").writeText(
            """rules:
              type-enum:
                - 2
                - always
                - [feat, fix]
              scope-enum:
                - 2
                - always
                - [api, docs]
              subject-full-stop:
                - 1
                - never
                - .
            """.trimIndent(),
        )
        val config = CommitlintConfigLoader.load(dir, types)
        assertEquals(listOf("feat", "fix"), config.typeEnum)
        assertEquals(listOf("api", "docs"), config.scopeEnum)
        assertEquals(1, config.rules["subject-full-stop"]!!.level)
    }

    @Test
    fun `reads the package json commitlint field`(@TempDir dir: File) {
        File(dir, "package.json").writeText(
            "{\"name\":\"x\",\"commitlint\":{\"rules\":{\"type-enum\":[2,\"always\",[\"docs\"]]}}}",
        )
        val config = CommitlintConfigLoader.load(dir, types)
        assertEquals(listOf("docs"), config.typeEnum)
    }

    @Test
    fun `javascript config is reported but never executed`(@TempDir dir: File) {
        File(dir, ".commitlintrc.js").writeText("module.exports = { rules: {} }")
        val config = CommitlintConfigLoader.load(dir, types)
        assertNotNull(config.warning)
        assertFalse(config.fromFile)
        assertTrue(config.typeEnum!!.contains("feat"))
    }

    @Test
    fun `level 0 disables an inherited preset rule`(@TempDir dir: File) {
        File(dir, ".commitlintrc.json").writeText(
            "{\"extends\":[\"@commitlint/config-conventional\"]," +
                "\"rules\":{\"header-max-length\":[0,\"always\",100]}}",
        )
        val config = CommitlintConfigLoader.load(dir, types)
        assertEquals(0, config.rules["header-max-length"]!!.level)
        assertFalse(config.rules["header-max-length"]!!.enabled)
    }

    @Test
    fun `named and numeric-string levels are understood`(@TempDir dir: File) {
        File(dir, ".commitlintrc.json").writeText(
            "{\"rules\":{\"subject-max-length\":[\"warn\",\"always\",50]," +
                "\"subject-empty\":[\"2\",\"never\"]}}",
        )
        val config = CommitlintConfigLoader.load(dir, types)
        assertEquals(1, config.rules["subject-max-length"]!!.level)
        assertEquals(2, config.rules["subject-empty"]!!.level)
    }

    @Test
    fun `a config with only unknown extends falls back to settings with a warning`(@TempDir dir: File) {
        File(dir, ".commitlintrc.json").writeText("{\"extends\":[\"unknown-preset\"]}")
        val config = CommitlintConfigLoader.load(dir, types)
        assertNotNull(config.warning)
        assertTrue(config.typeEnum!!.contains("feat"))
    }
}
