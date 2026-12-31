package com.caye.commithelper.commitlint

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CommitMessageLinterTest {

    private fun rule(name: String, level: Int = 2, condition: String = "always", vararg values: String) =
        CommitlintRule(name, level, condition, values.toList())

    private fun config(vararg rules: CommitlintRule) = CommitlintConfig(rules.associateBy { it.name }, "test")

    private fun rules(vararg pairs: Pair<String, CommitlintRule>) = CommitlintConfig(pairs.toMap(), "test")

    private fun conventional() = CommitlintConfig(CommitlintConfigLoader.conventionalRules(), "test")

    @Test
    fun `a conventional message passes the conventional preset`() {
        val result = CommitMessageLinter.lint(
            "feat(api): add endpoint\n\nBody line\n\nBREAKING CHANGE: changed\n",
            conventional(),
        )
        assertTrue(result.problems.isEmpty(), result.summary())
    }

    @Test
    fun `type-enum reports a forbidden type`() {
        val result = CommitMessageLinter.lint("chore: tidy", config(rule("type-enum", 2, "always", "feat", "fix")))
        assertEquals(1, result.problems.size)
        assertEquals("type-enum", result.problems.single().rule)
        assertTrue(result.hasErrors)
    }

    @Test
    fun `scope-enum reports a forbidden scope`() {
        val result = CommitMessageLinter.lint("feat(other): add", config(rule("scope-enum", 1, "always", "api")))
        assertEquals("scope-enum", result.problems.single().rule)
        assertEquals(1, result.warnings.size)
        assertFalse(result.hasErrors, "a level 1 rule is a warning, not an error")
    }

    @Test
    fun `subject-full-stop flags and mechanically removes the trailing period`() {
        val cfg = config(rule("subject-full-stop", 2, "never", "."))
        val message = "feat: add endpoint."
        val result = CommitMessageLinter.lint(message, cfg)
        assertEquals("subject-full-stop", result.problems.single().rule)
        assertEquals("feat: add endpoint", CommitMessageLinter.applyMechanicalFixes(message, cfg))
        assertTrue(CommitMessageLinter.canFixMechanically(message, cfg))
    }

    @Test
    fun `subject max length and header max length are reported`() {
        val cfg = config(rule("subject-max-length", 2, "always", "10"))
        val result = CommitMessageLinter.lint("feat: a very long subject", cfg)
        assertEquals("subject-max-length", result.problems.single().rule)
        assertTrue(result.problems.single().message.contains("10"))

        val header = CommitMessageLinter.lint("feat: a very long subject", config(rule("header-max-length", 2, "always", "10")))
        assertEquals("header-max-length", header.problems.single().rule)
    }

    @Test
    fun `header-trim catches whitespace and the mechanical fix trims it`() {
        val cfg = config(rule("header-trim", 2, "always"))
        val result = CommitMessageLinter.lint(" feat: x ", cfg)
        assertEquals("header-trim", result.problems.single().rule)
        assertEquals("feat: x", CommitMessageLinter.applyMechanicalFixes(" feat: x ", cfg))
    }

    @Test
    fun `body-leading-blank and body-max-line-length are checked`() {
        val leading = CommitMessageLinter.lint("feat: x\nbody text", config(rule("body-leading-blank", 1, "always")))
        assertEquals("body-leading-blank", leading.problems.single().rule)
        val ok = CommitMessageLinter.lint("feat: x\n\nbody text", config(rule("body-leading-blank", 1, "always")))
        assertTrue(ok.problems.isEmpty())

        val long = CommitMessageLinter.lint("feat: x\n\n" + "a".repeat(120), config(rule("body-max-line-length", 2, "always", "100")))
        assertEquals("body-max-line-length", long.problems.single().rule)
        assertTrue(long.problems.single().message.contains("120"))
    }

    @Test
    fun `footer-leading-blank and footer max length are checked`() {
        val noBlank = CommitMessageLinter.lint("feat: x\n\nbody\nRefs: #1", config(rule("footer-leading-blank", 1, "always")))
        assertEquals("footer-leading-blank", noBlank.problems.single().rule)
        val withBlank = CommitMessageLinter.lint("feat: x\n\nbody\n\nRefs: #1", config(rule("footer-leading-blank", 1, "always")))
        assertTrue(withBlank.problems.isEmpty())

        val longFooter = CommitMessageLinter.lint(
            "feat: x\n\nBREAKING CHANGE: " + "a".repeat(120),
            config(rule("footer-max-line-length", 2, "always", "100")),
        )
        assertEquals("footer-max-line-length", longFooter.problems.single().rule)
    }

    @Test
    fun `empty rules work in both directions`() {
        val cfg = config(rule("body-empty", 2, "always"))
        assertTrue(CommitMessageLinter.lint("feat: x", cfg).problems.isEmpty())
        assertEquals("body-empty", CommitMessageLinter.lint("feat: x\n\nbody", cfg).problems.single().rule)
        val never = config(rule("body-empty", 2, "never"))
        assertTrue(CommitMessageLinter.lint("feat: x\n\nbody", never).problems.isEmpty())
        assertEquals("body-empty", CommitMessageLinter.lint("feat: x", never).problems.single().rule)
    }

    @Test
    fun `scope-empty and subject-empty are checked`() {
        val cfg = rules(
            "scope-empty" to rule("scope-empty", 2, "never"),
            "subject-empty" to rule("subject-empty", 2, "never"),
        )
        assertEquals("scope-empty", CommitMessageLinter.lint("feat: x", cfg).problems.single().rule)
        assertTrue(CommitMessageLinter.lint("feat(api): x", cfg).problems.isEmpty())
        val missing = CommitMessageLinter.lint("feat(api): ", cfg)
        assertTrue(missing.problems.any { it.rule == "subject-empty" })
    }

    @Test
    fun `a disabled rule is ignored`() {
        val result = CommitMessageLinter.lint("chore: x", config(rule("type-enum", 0, "always", "feat")))
        assertTrue(result.problems.isEmpty())
    }

    @Test
    fun `fallback config accepts a conventional message and flags an unknown type`() {
        val cfg = CommitlintConfigLoader.fallback(com.caye.commithelper.template.DefaultTemplates.DEFAULT_TYPES)
        assertTrue(CommitMessageLinter.lint("feat: add thing", cfg).problems.isEmpty())
        val bad = CommitMessageLinter.lint("nope: add thing", cfg)
        assertTrue(bad.problems.any { it.rule == "type-enum" })
    }

    @Test
    fun `parse exposes type scope subject and bang`() {
        val parsed = CommitMessageLinter.parse("feat(api)!: add endpoint\n\nbody\n\nRefs: #1")
        assertEquals("feat", parsed.type)
        assertEquals("api", parsed.scope)
        assertEquals("add endpoint", parsed.subject)
        assertTrue(parsed.bang)
        assertTrue(parsed.bodyPresent)
        assertTrue(parsed.footerPresent)
        assertEquals(listOf("Refs: #1"), parsed.footerLines)
    }

    @Test
    fun `mechanical fixes trim trailing whitespace on every line`() {
        val cfg = config(rule("subject-full-stop", 2, "never", "."))
        assertEquals("feat: x\n\nbody", CommitMessageLinter.applyMechanicalFixes("feat: x  \n\nbody   ", cfg))
    }
}
