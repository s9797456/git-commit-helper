package com.caye.commithelper.compose

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ComposeMessageBuilderTest {

    @Test
    fun `builds a full conventional message with breaking footer and issue`() {
        val fields = ComposeFields(
            type = "feat",
            scope = "api",
            subject = "add endpoint",
            body = "Details",
            breaking = true,
            breakingDescription = "the response shape changed",
            issue = "PROJ-123",
        )
        assertEquals(
            "feat(api)!: add endpoint\n\nDetails\n\nBREAKING CHANGE: the response shape changed\nRefs: PROJ-123\n",
            ComposeMessageBuilder.build(fields),
        )
    }

    @Test
    fun `without a scope or body the header is compact`() {
        val fields = ComposeFields(type = "fix", subject = "handle null")
        assertEquals("fix: handle null\n", ComposeMessageBuilder.build(fields))
        assertFalse(ComposeMessageBuilder.build(fields).contains("!"))
    }

    @Test
    fun `breaking without a description is a warning, not a footer`() {
        val fields = ComposeFields(type = "feat", subject = "x", breaking = true, breakingDescription = " ")
        val message = ComposeMessageBuilder.build(fields)
        assertTrue(message.startsWith("feat!: x"))
        assertFalse(message.contains("BREAKING CHANGE"))
        assertEquals(1, ComposeMessageBuilder.warnings(fields).size)
    }

    @Test
    fun `scope-enum restricts the scope candidates`() {
        val candidates = ComposeSuggestions.scopeCandidates(
            scopeEnum = listOf("api", "ui"),
            changedPaths = listOf("docs/readme.md"),
            recentSubjects = listOf("feat(other): x"),
        )
        assertTrue(candidates.restricted)
        assertEquals(listOf("api", "ui"), candidates.values)
    }

    @Test
    fun `without scope-enum candidates come from top-level dirs and recent subjects`() {
        val candidates = ComposeSuggestions.scopeCandidates(
            scopeEnum = null,
            changedPaths = listOf("src/main/App.kt", "docs/a.md", "README.md"),
            recentSubjects = listOf("feat(api): endpoint", "fix: typo", "chore(build)!: bump"),
        )
        assertFalse(candidates.restricted)
        assertEquals(listOf("src", "docs", "api", "build"), candidates.values)
    }

    @Test
    fun `top-level dirs ignore files in the repository root`() {
        assertEquals(listOf("src"), ComposeSuggestions.topLevelDirs(listOf("src/a.kt", "README.md")))
    }

    @Test
    fun `only the last 100 subjects contribute scopes`() {
        val subjects = (1..120).map { "feat(s$it): change $it" }
        val scopes = ComposeSuggestions.scopesFromSubjects(subjects)
        assertEquals(100, scopes.size)
        assertTrue(scopes.contains("s120"))
        assertFalse(scopes.contains("s1"))
    }
}
