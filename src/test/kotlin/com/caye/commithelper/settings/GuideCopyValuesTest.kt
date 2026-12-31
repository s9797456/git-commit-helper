package com.caye.commithelper.settings

import com.caye.commithelper.i18n.CommitHelperBundle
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

    fun testTemplateLabelDoesNotEmbedPlaceholdersAndHintExplainsItemsAndItemLine() {
        assertFalse(CommitHelperBundle.message("settings.content.formatTemplate").contains("{"))
        val formatHint = CommitHelperBundle.message("settings.content.formatTemplateHint")
        assertTrue(formatHint.contains("{subject}"))
        assertTrue(formatHint.contains("{items}"))
        assertTrue(formatHint.contains("Item line"))
        val itemHint = CommitHelperBundle.message("settings.content.itemLineHint")
        assertTrue(itemHint.contains("{type}"))
        assertTrue(itemHint.contains("{scope}"))
        assertTrue(itemHint.contains("{text}"))
    }
}
