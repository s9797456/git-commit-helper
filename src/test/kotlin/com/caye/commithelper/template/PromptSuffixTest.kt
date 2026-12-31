package com.caye.commithelper.template

import com.caye.commithelper.model.ChangeKind
import com.caye.commithelper.model.FileChange
import com.caye.commithelper.model.FilterResult
import com.caye.commithelper.settings.CommitType
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class PromptSuffixTest {

    private val filterResult = FilterResult(
        included = listOf(FileChange("src/App.kt", ChangeKind.MODIFIED, 1, 0, "+a")),
        omittedFiles = emptyList(),
        diffText = "--- src/App.kt\n+a",
        fileListText = "modified src/App.kt (+1/-0)",
        sampled = false,
        totalFilesSeen = 1,
    )

    private val types = listOf(CommitType("feat", "new feature"))

    @Test
    fun `the prompt suffix is appended verbatim after the base prompt`() {
        val rendered = PromptBuilder.build(
            promptTemplate = "Summarize:\n{diff}",
            language = "English",
            formatTemplate = DefaultTemplates.FORMAT,
            skeleton = null,
            filterResult = filterResult,
            types = types,
            promptSuffix = "  Always mention the migration.  ",
        )
        assertTrue(rendered.contains("Additional instructions from the user (must be followed):\nAlways mention the migration."))
        assertTrue(rendered.trimEnd().endsWith("Always mention the migration."))
    }

    @Test
    fun `a blank prompt suffix changes nothing`() {
        val without = PromptBuilder.build(
            "Summarize:\n{diff}", "English", DefaultTemplates.FORMAT, null, filterResult, types,
        )
        val blank = PromptBuilder.build(
            "Summarize:\n{diff}", "English", DefaultTemplates.FORMAT, null, filterResult, types,
            promptSuffix = "   ",
        )
        assertFalse(blank.contains("Additional instructions from the user"))
        assertTrue(without.trimEnd().endsWith(blank.trimEnd()))
    }

    @Test
    fun `the format prompt also receives the suffix`() {
        val rendered = FormatPromptBuilder.build(
            language = "English",
            formatTemplate = DefaultTemplates.FORMAT,
            types = types,
            currentMessage = "feat: old",
            guidance = "",
            promptSuffix = "Keep the ticket number.",
        )
        assertTrue(rendered.contains("Additional instructions from the user (must be followed):\nKeep the ticket number."))
    }
}
