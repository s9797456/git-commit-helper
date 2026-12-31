package com.caye.commithelper.compose

import com.caye.commithelper.i18n.CommitHelperBundle

/** Raw values of the Compose Commit Message dialog. */
data class ComposeFields(
    val type: String = "",
    val scope: String = "",
    val subject: String = "",
    val body: String = "",
    val breaking: Boolean = false,
    val breakingDescription: String = "",
    val issue: String = "",
)

/** Builds a Conventional-Commits-style message from the dialog fields. Pure and testable. */
object ComposeMessageBuilder {

    fun header(fields: ComposeFields): String {
        val type = fields.type.trim()
        val scope = fields.scope.trim()
        val subject = fields.subject.trim()
        val prefix = StringBuilder()
        if (type.isNotEmpty() || scope.isNotEmpty()) {
            prefix.append(type)
            if (scope.isNotEmpty()) prefix.append('(').append(scope).append(')')
            if (fields.breaking) prefix.append('!')
            prefix.append(": ")
        }
        return prefix.toString() + subject
    }

    fun build(fields: ComposeFields): String {
        val parts = ArrayList<String>()
        parts.add(header(fields))
        val body = fields.body.trim()
        if (body.isNotEmpty()) parts.add(body)

        val footer = ArrayList<String>()
        val description = fields.breakingDescription.trim()
        if (fields.breaking && description.isNotEmpty()) {
            footer.add("BREAKING CHANGE: " + description)
        }
        val issue = fields.issue.trim()
        if (issue.isNotEmpty()) footer.add("Refs: " + issue)
        if (footer.isNotEmpty()) parts.add(footer.joinToString("\n"))
        return parts.joinToString("\n\n") + "\n"
    }

    /** Warnings that are not lint errors: currently only an empty breaking description. */
    fun warnings(fields: ComposeFields): List<String> {
        if (fields.breaking && fields.breakingDescription.isBlank()) {
            return listOf(CommitHelperBundle.message("dialog.compose.breakingDescriptionMissing"))
        }
        return emptyList()
    }
}

/** Scope candidates for the Compose dialog. */
object ComposeSuggestions {

    data class ScopeCandidates(
        val values: List<String>,
        /** True when commitlint scope-enum exists: only those values may be used. */
        val restricted: Boolean,
    )

    private val SCOPE_IN_SUBJECT = Regex("^[A-Za-z0-9_-]+\\(([^)]+)\\)!?: ")

    fun scopeCandidates(
        scopeEnum: List<String>?,
        changedPaths: List<String>,
        recentSubjects: List<String>,
    ): ScopeCandidates {
        val enumValues = scopeEnum?.map { it.trim() }?.filter { it.isNotEmpty() }?.distinct()
        if (!enumValues.isNullOrEmpty()) {
            return ScopeCandidates(enumValues, restricted = true)
        }
        val values = LinkedHashSet<String>()
        values.addAll(topLevelDirs(changedPaths))
        values.addAll(scopesFromSubjects(recentSubjects))
        return ScopeCandidates(values.toList(), restricted = false)
    }

    fun topLevelDirs(paths: List<String>): List<String> {
        val dirs = LinkedHashSet<String>()
        for (path in paths) {
            val normalized = path.replace('\\', '/').trimStart('/')
            if (!normalized.contains('/')) continue
            val top = normalized.substringBefore('/')
            if (top.isNotBlank()) dirs.add(top)
        }
        return dirs.toList()
    }

    fun scopesFromSubjects(subjects: List<String>): List<String> {
        val scopes = LinkedHashSet<String>()
        for (subject in subjects.takeLast(100)) {
            val match = SCOPE_IN_SUBJECT.find(subject.trim()) ?: continue
            val scope = match.groupValues[1].trim()
            if (scope.isNotEmpty()) scopes.add(scope)
        }
        return scopes.toList()
    }
}
