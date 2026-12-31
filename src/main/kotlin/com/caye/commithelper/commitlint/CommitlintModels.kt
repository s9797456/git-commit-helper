package com.caye.commithelper.commitlint

/** One parsed commitlint rule. level: 0 = off, 1 = warning, 2 = error. */
data class CommitlintRule(
    val name: String,
    val level: Int,
    val condition: String = "always",
    val values: List<String> = emptyList(),
) {
    val enabled: Boolean get() = level > 0

    fun stringValue(default: String = ""): String = values.firstOrNull() ?: default

    fun intValue(default: Int): Int = values.firstOrNull()?.toIntOrNull() ?: default
}

/**
 * The static commitlint-compatible configuration used by the validation gate.
 *
 * [source] is a short label shown next to problems (the config file name, or "plugin settings").
 * [warning] is non-null when a config file existed but could not be used (or an extends entry
 * was ignored), in which case the plugin falls back to its own settings.
 */
data class CommitlintConfig(
    val rules: Map<String, CommitlintRule> = emptyMap(),
    val source: String = "",
    val warning: String? = null,
    val fromFile: Boolean = false,
) {
    /** Allowed types from a type-enum rule, or null when no usable rule exists. */
    val typeEnum: List<String>?
        get() = rules["type-enum"]?.takeIf { it.enabled }?.values?.takeIf { it.isNotEmpty() }

    /** Allowed scopes from a scope-enum rule, or null when scopes are free text. */
    val scopeEnum: List<String>?
        get() = rules["scope-enum"]?.takeIf { it.enabled }?.values?.takeIf { it.isNotEmpty() }
}

/** Mechanical fixes the plugin is allowed to apply for the user with one click. */
enum class LintFix { TRIM_HEADER, REMOVE_SUBJECT_PERIOD, TRIM_TRAILING_WHITESPACE }

data class LintProblem(
    val rule: String,
    val severity: Int,
    val message: String,
    val fix: LintFix? = null,
) {
    val isError: Boolean get() = severity >= 2
}

data class LintResult(
    val problems: List<LintProblem>,
    val config: CommitlintConfig,
) {
    val errors: List<LintProblem> get() = problems.filter { it.severity >= 2 }
    val warnings: List<LintProblem> get() = problems.filter { it.severity == 1 }
    val hasErrors: Boolean get() = errors.isNotEmpty()
    val hasProblems: Boolean get() = problems.isNotEmpty()
    val hasFixable: Boolean get() = problems.any { it.fix != null }

    fun summary(): String = problems.joinToString("\n") { "- " + it.message }
}
