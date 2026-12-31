package com.caye.commithelper.commitlint

import com.caye.commithelper.i18n.CommitHelperBundle

/** A parsed Conventional-Commits-like message (header + body + footer). */
internal data class ParsedCommit(
    val header: String,
    val type: String?,
    val scope: String?,
    val bang: Boolean,
    val subject: String?,
    val bodyLines: List<String>,
    val footerLines: List<String>,
    val hasContentAfterHeader: Boolean,
    val leadingBlankAfterHeader: Boolean,
    val leadingBlankBeforeFooter: Boolean,
    val bodyPresent: Boolean,
    val footerPresent: Boolean,
)

/**
 * Validates a commit message against a [CommitlintConfig]. Pure logic: no I/O, no platform
 * classes, so every rule case is unit-testable.
 */
object CommitMessageLinter {

    /** commitlint config-conventional header pattern: type(scope)!: subject. */
    private val HEADER_REGEX = Regex("^([A-Za-z0-9_-]*)(?:\\(([^)]*)\\))?(!)?: (.*)$")

    private val FOOTER_TOKEN = Regex("^(?:BREAKING[ -]CHANGE|[A-Za-z][A-Za-z0-9-]*)(?:: | #)")

    internal fun parse(message: String): ParsedCommit {
        val normalized = message.replace("\r\n", "\n").replace('\r', '\n')
        val lines = normalized.split('\n')
        val header = lines.firstOrNull().orEmpty()
        val match = HEADER_REGEX.matchEntire(header)
        val type: String? = if (match != null) match.groupValues[1] else null
        val hasScope = match != null && match.groups[2] != null
        val scope: String? = if (hasScope) match?.groupValues?.get(2) else null
        val bang = match?.groupValues?.get(3) == "!"
        val subject: String? = if (match != null) match.groupValues[4] else null

        val rest = lines.drop(1)
        val contentStart = rest.indexOfFirst { it.isNotBlank() }
        if (contentStart < 0) {
            return ParsedCommit(
                header = header,
                type = type,
                scope = scope,
                bang = bang,
                subject = subject,
                bodyLines = emptyList(),
                footerLines = emptyList(),
                hasContentAfterHeader = false,
                leadingBlankAfterHeader = false,
                leadingBlankBeforeFooter = false,
                bodyPresent = false,
                footerPresent = false,
            )
        }

        val leadingBlankAfterHeader = contentStart > 0
        // Footer lines are recognized even without the leading blank line: the
        // footer-leading-blank rule needs to see them in order to report the missing blank.
        var footerStart = -1
        for (i in contentStart until rest.size) {
            val line = rest[i]
            if (line.isBlank() || !FOOTER_TOKEN.containsMatchIn(line)) continue
            footerStart = i
            break
        }

        val bodyEnd = if (footerStart >= 0) footerStart else rest.size
        val bodyLines = rest.subList(contentStart, bodyEnd).toList().dropLastWhile { it.isBlank() }
        val footerLines = if (footerStart >= 0) {
            rest.subList(footerStart, rest.size).toList().dropLastWhile { it.isBlank() }
        } else {
            emptyList()
        }
        val footerPresent = footerStart >= 0
        val leadingBlankBeforeFooter = footerPresent &&
            if (footerStart == contentStart) leadingBlankAfterHeader else rest[footerStart - 1].isBlank()

        return ParsedCommit(
            header = header,
            type = type,
            scope = scope,
            bang = bang,
            subject = subject,
            bodyLines = bodyLines,
            footerLines = footerLines,
            hasContentAfterHeader = true,
            leadingBlankAfterHeader = leadingBlankAfterHeader,
            leadingBlankBeforeFooter = leadingBlankBeforeFooter,
            bodyPresent = bodyLines.any { it.isNotBlank() },
            footerPresent = footerPresent,
        )
    }

    fun lint(message: String, config: CommitlintConfig): LintResult {
        val parsed = parse(message)
        val problems = ArrayList<LintProblem>()
        for ((name, rule) in config.rules) {
            if (rule.level <= 0) continue
            problems.addAll(evaluate(parsed, name, rule))
        }
        return LintResult(problems, config)
    }

    /**
     * Applies only mechanical fixes: trim header/trailing whitespace and remove a trailing
     * subject period when subject-full-stop is configured as `never`. Never touches wording.
     */
    fun applyMechanicalFixes(message: String, config: CommitlintConfig): String {
        val normalized = message.replace("\r\n", "\n").replace('\r', '\n')
        val lines = normalized.split('\n').map { it.trimEnd() }.toMutableList()
        if (lines.isEmpty()) return message
        lines[0] = lines[0].trim()
        val fullStop = config.rules["subject-full-stop"]
        if (fullStop != null && fullStop.level > 0 && fullStop.condition == "never") {
            val suffix = fullStop.stringValue(".")
            val match = HEADER_REGEX.matchEntire(lines[0])
            if (match != null && suffix.isNotEmpty()) {
                val rawSubject = match.groupValues[4]
                var subject = rawSubject.trimEnd()
                if (subject.endsWith(suffix)) subject = subject.removeSuffix(suffix).trimEnd()
                if (subject != rawSubject) {
                    lines[0] = lines[0].removeSuffix(rawSubject) + subject
                }
            }
        }
        return lines.joinToString("\n")
    }

    /** True when [applyMechanicalFixes] would change the message. */
    fun canFixMechanically(message: String, config: CommitlintConfig): Boolean =
        applyMechanicalFixes(message, config) != message

    // --- rule evaluation --------------------------------------------------------------------

    private fun evaluate(parsed: ParsedCommit, name: String, rule: CommitlintRule): List<LintProblem> {
        val severity = rule.level.coerceIn(1, 2)
        val always = rule.condition != "never"
        fun problem(message: String, fix: LintFix? = null) = LintProblem(name, severity, message, fix)

        return when (name) {
            "type-enum" -> {
                val type = parsed.type
                if (type.isNullOrEmpty()) return emptyList()
                val allowed = rule.values
                val matched = type in allowed
                if (always != matched) {
                    listOf(problem(CommitHelperBundle.message("commitlint.problem.type-enum", type, allowed.joinToString(", "))))
                } else {
                    emptyList()
                }
            }

            "scope-enum" -> {
                val scope = parsed.scope
                if (scope.isNullOrBlank()) return emptyList()
                val allowed = rule.values
                val matched = scope in allowed
                if (always != matched) {
                    listOf(problem(CommitHelperBundle.message("commitlint.problem.scope-enum", scope, allowed.joinToString(", "))))
                } else {
                    emptyList()
                }
            }

            "type-empty" -> {
                val empty = parsed.type.isNullOrEmpty()
                if (always == empty) emptyList() else listOf(problem(CommitHelperBundle.message("commitlint.problem.type-empty")))
            }

            "scope-empty" -> {
                val empty = parsed.scope.isNullOrBlank()
                if (always == empty) emptyList() else listOf(problem(CommitHelperBundle.message("commitlint.problem.scope-empty")))
            }

            "subject-empty" -> {
                val empty = parsed.subject.isNullOrBlank()
                if (always == empty) emptyList() else listOf(problem(CommitHelperBundle.message("commitlint.problem.subject-empty")))
            }

            "subject-full-stop" -> {
                val subject = parsed.subject ?: return emptyList()
                val suffix = rule.stringValue(".")
                val matched = suffix.isNotEmpty() && subject.endsWith(suffix)
                if (always == matched) emptyList() else listOf(
                    problem(
                        CommitHelperBundle.message("commitlint.problem.subject-full-stop", suffix),
                        if (!always) LintFix.REMOVE_SUBJECT_PERIOD else null,
                    ),
                )
            }

            "subject-max-length" -> {
                val max = rule.intValue(0)
                val length = parsed.subject?.length ?: 0
                val matched = length <= max
                if (always == matched) emptyList() else listOf(
                    problem(CommitHelperBundle.message("commitlint.problem.subject-max-length", length, max)),
                )
            }

            "header-max-length" -> {
                val max = rule.intValue(0)
                val length = parsed.header.length
                val matched = length <= max
                if (always == matched) emptyList() else listOf(
                    problem(CommitHelperBundle.message("commitlint.problem.header-max-length", length, max)),
                )
            }

            "header-trim" -> {
                val matched = parsed.header.trim() == parsed.header
                if (always == matched) emptyList() else listOf(
                    problem(
                        CommitHelperBundle.message("commitlint.problem.header-trim"),
                        if (always) LintFix.TRIM_HEADER else null,
                    ),
                )
            }

            "body-leading-blank" -> {
                if (!parsed.bodyPresent) return emptyList()
                val matched = parsed.leadingBlankAfterHeader
                if (always == matched) emptyList() else listOf(
                    problem(CommitHelperBundle.message("commitlint.problem.body-leading-blank")),
                )
            }

            "body-max-line-length" -> {
                val max = rule.intValue(0)
                val problems = ArrayList<LintProblem>()
                parsed.bodyLines.forEachIndexed { index, line ->
                    if (line.length > max) {
                        problems.add(
                            problem(
                                CommitHelperBundle.message(
                                    "commitlint.problem.body-max-line-length",
                                    index + 1, line.length, max,
                                ),
                            ),
                        )
                    }
                }
                problems
            }

            "footer-leading-blank" -> {
                if (!parsed.footerPresent) return emptyList()
                val matched = parsed.leadingBlankBeforeFooter
                if (always == matched) emptyList() else listOf(
                    problem(CommitHelperBundle.message("commitlint.problem.footer-leading-blank")),
                )
            }

            "footer-max-line-length" -> {
                val max = rule.intValue(0)
                val problems = ArrayList<LintProblem>()
                parsed.footerLines.forEachIndexed { index, line ->
                    if (line.length > max) {
                        problems.add(
                            problem(
                                CommitHelperBundle.message(
                                    "commitlint.problem.footer-max-line-length",
                                    index + 1, line.length, max,
                                ),
                            ),
                        )
                    }
                }
                problems
            }

            "body-empty" -> {
                val bodyEmpty = !parsed.bodyPresent
                if (always == bodyEmpty) emptyList() else listOf(
                    problem(
                        CommitHelperBundle.message(
                            if (always) "commitlint.problem.body-empty" else "commitlint.problem.body-empty.never",
                        ),
                    ),
                )
            }

            "footer-empty" -> {
                val footerEmpty = !parsed.footerPresent
                if (always == footerEmpty) emptyList() else listOf(
                    problem(
                        CommitHelperBundle.message(
                            if (always) "commitlint.problem.footer-empty" else "commitlint.problem.footer-empty.never",
                        ),
                    ),
                )
            }

            "type-case" -> {
                val type = parsed.type ?: return emptyList()
                if (type.isEmpty()) return emptyList()
                val style = rule.stringValue("lower-case")
                val matched = matchesCase(type, style)
                if (always == matched) emptyList() else listOf(
                    problem(CommitHelperBundle.message("commitlint.problem.type-case", style)),
                )
            }

            "subject-case" -> {
                val subject = parsed.subject ?: return emptyList()
                if (subject.isBlank()) return emptyList()
                val styles = rule.values
                if (styles.isEmpty()) return emptyList()
                val matches = styles.filter { matchesCase(subject, it) }
                val matched = if (always) matches.isNotEmpty() else matches.isNotEmpty()
                if (always) {
                    if (matched) emptyList() else listOf(
                        problem(CommitHelperBundle.message("commitlint.problem.subject-case.required", styles.joinToString(", "))),
                    )
                } else {
                    if (matches.isEmpty()) emptyList() else listOf(
                        problem(CommitHelperBundle.message("commitlint.problem.subject-case", matches.joinToString(", "))),
                    )
                }
            }

            else -> emptyList()
        }
    }

    /** A pragmatic subset of commitlint's case checks. */
    internal fun matchesCase(text: String, style: String): Boolean {
        val value = text.trim()
        if (value.isEmpty()) return false
        return when (style) {
            "lower-case" -> value == value.lowercase()
            "upper-case" -> value == value.uppercase()
            "sentence-case" -> value[0].isUpperCase() && value.drop(1) == value.drop(1).lowercase()
            "start-case" -> value.split(' ').all { it.isNotEmpty() && it[0].isUpperCase() }
            "pascal-case" -> Regex("^[A-Z][A-Za-z0-9]*$").matches(value)
            "camel-case" -> Regex("^[a-z][A-Za-z0-9]*$").matches(value)
            "kebab-case" -> Regex("^[a-z][a-z0-9]*(?:-[a-z0-9]+)*$").matches(value)
            "snake-case" -> Regex("^[a-z][a-z0-9]*(?:_[a-z0-9]+)*$").matches(value)
            else -> true
        }
    }
}
