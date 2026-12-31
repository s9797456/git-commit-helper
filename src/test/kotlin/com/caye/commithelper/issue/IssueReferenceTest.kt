package com.caye.commithelper.issue

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class IssueReferenceTest {

    @Test
    fun `extractAny accepts a github style number from the branch`() {
        assertEquals("#123", IssueKeyExtractor.extractAny("fix/#123-null", emptyList()))
        assertEquals("#42", IssueKeyExtractor.extractAny("main", listOf("fix: crash (#42)")))
    }

    @Test
    fun `extractAny still prefers a project key over a hash number`() {
        assertEquals("PROJ-9", IssueKeyExtractor.extractAny("feature/PROJ-9", listOf("see #123")))
    }

    @Test
    fun `extractAny returns null when nothing matches`() {
        assertNull(IssueKeyExtractor.extractAny("main", listOf("feat: no issue")))
    }

    @Test
    fun `issue reference validation accepts both forms only`() {
        assertTrue(IssueKeyExtractor.isValidReference("PROJ-123"))
        assertTrue(IssueKeyExtractor.isValidReference("#123"))
        assertFalse(IssueKeyExtractor.isValidReference("hello"))
        assertFalse(IssueKeyExtractor.isValidReference(""))
    }
}
