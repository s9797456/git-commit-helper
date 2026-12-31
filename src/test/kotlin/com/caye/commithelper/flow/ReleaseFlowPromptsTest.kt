package com.caye.commithelper.flow

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ReleaseFlowPromptsTest {
    @Test
    fun parsesBranchSuggestionFromJson() {
        assertEquals("feat/00.02.01", ReleaseFlowPrompts.parseBranchName("""{"branchName":"feat/00.02.01","reason":"next patch"}"""))
        assertEquals("feat/v00.03.00", ReleaseFlowPrompts.parseBranchName("""{"branchName":"feat/v00.03.00"}"""))
    }

    @Test
    fun parsesBranchSuggestionFromPlainLine() {
        assertEquals("feat/00.02.01", ReleaseFlowPrompts.parseBranchName("feat/00.02.01"))
    }

    @Test
    fun parsesTagNameAndMessage() {
        val s = ReleaseFlowPrompts.parseTagSuggestion("""{"tagName":"v00.01.00.261225.01.dev","tagMessage":"Release notes"}""")
        assertNotNull(s)
        assertEquals("v00.01.00.261225.01.dev", s!!.tagName)
        assertEquals("Release notes", s.tagMessage)
    }

    @Test
    fun rejectsInvalidGitRefNames() {
        assertTrue(ReleaseFlowPrompts.isValidBranchName("feat/00.02.01"))
        assertTrue(ReleaseFlowPrompts.isValidTagName("v00.01.00.261224.01.Beta"))
        assertFalse(ReleaseFlowPrompts.isValidBranchName("feat 00.02.01"))
        assertFalse(ReleaseFlowPrompts.isValidBranchName("feat/../bad"))
        assertFalse(ReleaseFlowPrompts.isValidTagName(""))
        assertFalse(ReleaseFlowPrompts.isValidTagName("bad..tag"))
    }

    @Test
    fun promptIncludesExamplesAndDiff() {
        val p = ReleaseFlowPrompts.branchPrompt("feat: add flow", "diff --git a/A b/A", listOf("feat/00.01.00"), listOf("main"))
        assertTrue(p.contains("feat/00.01.00"))
        assertTrue(p.contains("feat: add flow"))
        assertTrue(p.contains("diff --git"))
    }

    @Test
    fun branchPromptTreatsExamplesAsStyleAuthorityAndEnforcesUniqueness() {
        val p = ReleaseFlowPrompts.branchPrompt("feat: add flow", "diff --git a/A b/A", listOf("feat/00.01.00"), listOf("main"))
        assertTrue(p.contains("style authority"))
        assertTrue(p.contains("must not duplicate"))
        assertTrue(p.contains("Do not copy an example verbatim"))
        assertTrue(p.contains("at most 60 characters"))
        assertTrue(p.contains("branchName"))
    }

    @Test
    fun tagPromptRequiresAnnotatedMessageFromDiff() {
        val p = ReleaseFlowPrompts.tagPrompt("feat: add flow", "diff --git a/A b/A", "feat/x", "v1.2.0\n1.2.1", listOf("v1.2.0"))
        assertTrue(p.contains("tag rules and examples"))
        assertTrue(p.contains("v1.2.0"))
        assertTrue(p.contains("Existing tags"))
        assertTrue(p.contains("annotated tag message"))
        assertTrue(p.contains("1-5 short bullets"))
        assertTrue(p.contains("do not fabricate facts"))
    }
}
