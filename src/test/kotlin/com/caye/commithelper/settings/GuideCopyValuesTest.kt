package com.caye.commithelper.settings

import com.caye.commithelper.i18n.CommitHelperBundle
import com.caye.commithelper.settings.BuiltIns
import com.caye.commithelper.settings.CommitHelperSettings
import com.caye.commithelper.settings.CommitTemplate
import com.caye.commithelper.settings.ui.GuideCopyValues
import com.caye.commithelper.template.DefaultTemplates
import com.intellij.testFramework.fixtures.BasePlatformTestCase

/** Regression for the guide copy buttons: copy the real defaults, not the short trivia values. */
class GuideCopyValuesTest : BasePlatformTestCase() {

    fun testFormatTemplateCopyIsTheShippedDefault() {
        assertEquals(DefaultTemplates.FORMAT, GuideCopyValues.formatTemplate)
        assertTrue(GuideCopyValues.formatTemplate.contains("{subject}"))
        assertTrue(GuideCopyValues.formatTemplate.contains("{items}"))
    }

    fun testItemLineCopyIsTheShippedDefault() {
        assertEquals(DefaultTemplates.ITEM_LINE, GuideCopyValues.itemLine)
        assertTrue(GuideCopyValues.itemLine.contains("{type}"))
        assertTrue(GuideCopyValues.itemLine.contains("{scope}"))
    }

    fun testSampleMessageIsActuallyRenderedFromShippedDefaults() {
        assertEquals(
            "feat(settings): split configuration into pages\n" +
                "\n" +
                "- [feat] (settings) add General, LLM and Commit Content pages\n" +
                "- [fix] (template) keep the built-in template read-only\n" +
                "- [docs] document the project defaults page\n",
            GuideCopyValues.sampleMessage,
        )
        assertFalse(GuideCopyValues.sampleMessage.contains("Added[if any]"))
        assertFalse(GuideCopyValues.sampleMessage.contains("{items}"))
    }

    fun testTemplateExampleTableMatchesEveryPlaceholderToOneExampleValue() {
        assertFalse(CommitHelperBundle.message("settings.content.formatTemplate").contains("{"))
        val example = CommitHelperBundle.message("settings.content.templateExample")
        assertTrue(example.contains("<table"))
        for (token in listOf("{subject}", "{items}", "{issue}", "{skeleton}", "{type}", "{scope}", "{scopeRaw}", "{text}")) {
            assertTrue("example table must contain $token", example.contains("<code>$token</code>"))
        }
        assertTrue(example.contains("%SAMPLE%"))
        assertTrue(example.contains("%FORMAT%"))
        assertTrue(example.contains("%ITEM_LINE%"))
        assertTrue(example.contains("%SUBJECT%"))
    }

    fun testCopyValuesFollowTheCurrentDefaultTemplateInThisIdea() {
        val state = CommitHelperSettings.getInstance().state
        val originalId = state.defaultTemplateId
        val custom = CommitTemplate(
            id = "guide-copy-test-template",
            name = "Guide copy test",
            format = "SUBJECT={subject}\nISSUE={issue}\nBODY={items}",
            itemLine = "> [{type}] {text}",
            builtIn = false,
        )
        state.commitTemplates.add(custom)
        state.defaultTemplateId = custom.id
        try {
            assertEquals(custom.format, GuideCopyValues.formatTemplate)
            assertEquals(custom.itemLine, GuideCopyValues.itemLine)
            assertTrue(GuideCopyValues.sampleMessage.startsWith("SUBJECT=feat(settings): split configuration into pages"))
            assertTrue(GuideCopyValues.sampleMessage.contains("> [feat] add General, LLM and Commit Content pages"))
        } finally {
            state.commitTemplates.removeAll { it.id == custom.id }
            state.defaultTemplateId = originalId.ifBlank { BuiltIns.TEMPLATE_ID }
        }
    }
}
