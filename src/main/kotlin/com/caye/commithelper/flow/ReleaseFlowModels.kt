package com.caye.commithelper.flow

import com.google.gson.JsonParser

data class TagSuggestion(val tagName: String, val tagMessage: String = "")

data class ReleaseOptions(
    val branchName: String,
    val commitMessage: String,
    val tagName: String = "",
    val tagMessage: String = "",
    val commit: Boolean,
    val push: Boolean,
    val tag: Boolean,
    val mergeTarget: String? = null,
    val remote: String = "",
)

data class ReleaseResult(
    val success: Boolean,
    val completed: List<String>,
    val error: String? = null,
)

object ReleaseFlowPrompts {

    fun branchPrompt(
        commitMessage: String,
        diffText: String,
        examples: List<String>,
        branches: List<String>,
    ): String = buildString {
        appendLine("You are a Git branch naming assistant. Suggest ONE branch name for this change set.")
        appendLine()
        appendLine("User-supplied branch-name examples — these are the style authority. Infer the prefix, separators, casing and any number/version/date scheme from them; do not force SemVer or a generic prefix when the examples do not use one.")
        val cleanExamples = examples.filter { it.isNotBlank() }.take(20)
        if (cleanExamples.isEmpty()) appendLine("- (none supplied: use a short, lowercase, hyphenated description)")
        else cleanExamples.forEach { appendLine("- " + it) }
        appendLine("Do not copy an example verbatim; derive a name for the current change, following the examples' pattern.")
        appendLine()
        appendLine("Existing local branches (the suggestion must not duplicate any of these):")
        branches.take(60).forEach { appendLine("- " + it) }
        appendLine()
        appendLine("Commit message (may have been edited by the user):")
        appendLine(commitMessage.take(4000))
        appendLine()
        appendLine("Code change diff excerpt (source of truth for what changed):")
        appendLine(diffText.take(12000))
        appendLine()
        appendLine("Rules:")
        appendLine("- Return one valid Git branch name: no whitespace, no .., ~, ^, :, ?, *, [ or \\, no leading '-', no trailing '/', no trailing '.', and not ending in .lock.")
        appendLine("- Match the naming style of the examples exactly where they show a pattern. If they encode date/version/ticket data, continue that pattern; otherwise do not invent such data.")
        appendLine("- Keep it short (at most 60 characters) and descriptive of this change rather than generic.")
        appendLine("- Use the same language/case/separators as the examples; unique against the branch list above.")
        appendLine()
        appendLine("Return STRICT JSON only, with no Markdown or commentary:")
        appendLine("{\"branchName\":\"...\",\"reason\":\"one short sentence\"}")
    }

    fun tagPrompt(
        commitMessage: String,
        diffText: String,
        branchName: String,
        tagRules: String,
        existingTags: List<String>,
    ): String = buildString {
        appendLine("You are a release tagging assistant. Suggest ONE annotated Git tag name and its tag message for this release.")
        appendLine()
        appendLine("User-supplied tag rules and examples — treat them as the authority for tag naming and tag-message content. Apply every explicit rule exactly; infer prefix, separators, date/version ordering, suffixes and casing from the examples instead of imposing a fixed SemVer or generic scheme on them.")
        appendLine(tagRules.take(4000))
        appendLine()
        appendLine("Existing tags (the suggestion must not duplicate any of these):")
        existingTags.take(80).forEach { appendLine("- " + it) }
        appendLine()
        appendLine("Branch: " + branchName)
        appendLine("Commit message (may have been edited by the user):")
        appendLine(commitMessage.take(4000))
        appendLine()
        appendLine("Code change diff excerpt (source of truth for what changed):")
        appendLine(diffText.take(12000))
        appendLine()
        appendLine("Rules:")
        appendLine("- tagName must match the examples' pattern, be a valid Git tag name and be unique. Do not wrap it in refs/tags/, quotes or whitespace.")
        appendLine("- tagMessage must be the annotated tag message, in the same language as the commit message. Follow any tag-message rules/template the user supplied first.")
        appendLine("- Otherwise write: one concise release summary line, then 1-5 short bullets covering only notable features/fixes that are supported by the commit message or diff. Do not list filenames unless essential; do not fabricate facts.")
        appendLine("- Do not add Markdown headings or code fences.")
        appendLine()
        appendLine("Return STRICT JSON only, with no Markdown or commentary:")
        appendLine("{\"tagName\":\"...\",\"tagMessage\":\"...\"}")
    }

    fun parseBranchName(raw: String): String? {
        val obj = parseObject(raw)
        val fromJson = obj?.get("branchName")?.takeIf { it.isJsonPrimitive }?.asString
            ?: obj?.get("branch")?.takeIf { it.isJsonPrimitive }?.asString
            ?: obj?.get("name")?.takeIf { it.isJsonPrimitive }?.asString
        val value = fromJson ?: firstNonEmptyLine(raw)?.let(::unwrap)
        return value?.trim()?.takeIf { it.isNotEmpty() }
    }

    fun parseTagSuggestion(raw: String): TagSuggestion? {
        val obj = parseObject(raw)
        val name = obj?.get("tagName")?.takeIf { it.isJsonPrimitive }?.asString
            ?: obj?.get("tag")?.takeIf { it.isJsonPrimitive }?.asString
            ?: obj?.get("name")?.takeIf { it.isJsonPrimitive }?.asString
            ?: firstNonEmptyLine(raw)?.let(::unwrap)
        if (name.isNullOrBlank()) return null
        val message = obj?.get("tagMessage")?.takeIf { it.isJsonPrimitive }?.asString
            ?: obj?.get("message")?.takeIf { it.isJsonPrimitive }?.asString
            ?: obj?.get("description")?.takeIf { it.isJsonPrimitive }?.asString
            ?: ""
        return TagSuggestion(name.trim(), message.trim())
    }

    fun isValidBranchName(name: String): Boolean = validRef(name, branch = true)

    fun isValidTagName(name: String): Boolean = validRef(name, branch = false)

    private fun validRef(name: String, branch: Boolean): Boolean {
        val value = name.trim()
        if (value.isEmpty() || value.length > 240) return false
        if (value.startsWith("-") || value.endsWith("/") || value.startsWith("/") || value.endsWith(".")) return false
        if (value.contains("..") || value.contains("//") || value.contains("@{") || value.contains("\\")) return false
        if (value.endsWith(".lock")) return false
        if (value.any { it.code <= 32 || it == '~' || it == '^' || it == ':' || it == '?' || it == '*' || it == '[' || it == ']' }) return false
        if (branch && value == "@") return false
        return value.isNotBlank()
    }

    private fun parseObject(raw: String): com.google.gson.JsonObject? {
        val text = strip(raw)
        val candidates = listOf(text, stripFences(text), extractObject(text))
        for (candidate in candidates) {
            if (candidate.isNullOrBlank()) continue
            try {
                val root = JsonParser.parseString(candidate)
                if (root.isJsonObject) return root.asJsonObject
            } catch (_: Exception) { }
        }
        return null
    }

    private fun strip(raw: String): String = raw.trim()
    private fun stripFences(raw: String): String {
        val trimmed = raw.trim()
        if (!trimmed.startsWith("```")) return trimmed
        val body = trimmed.removePrefix("```").substringAfter('\n', "")
        val end = body.lastIndexOf("```")
        return (if (end >= 0) body.substring(0, end) else body).trim()
    }
    private fun extractObject(raw: String): String? {
        val start = raw.indexOf('{')
        val end = raw.lastIndexOf('}')
        return if (start >= 0 && end > start) raw.substring(start, end + 1) else null
    }
    private fun firstNonEmptyLine(raw: String): String? = stripFences(raw).lines().map { it.trim() }.firstOrNull { it.isNotEmpty() }
    private fun unwrap(value: String): String = value.trim().trim('"').trim('\'').trim().removePrefix("`").removeSuffix("`").trim()
}
